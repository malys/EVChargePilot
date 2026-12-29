package com.evsuite.chargepilot

import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.ServiceConnection
import android.os.Bundle
import android.os.Handler
import android.text.style.AbsoluteSizeSpan
import android.text.Spanned
import android.text.SpannableString
import android.os.IBinder
import android.os.Looper
import android.view.View
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import com.evsuite.chargepilot.databinding.ActivityChargeStopBinding
import com.evsuite.chargepilot.route.DestinationFavorites
import com.evsuite.chargepilot.route.LocationSource
import com.google.android.material.button.MaterialButton
import com.evsuite.chargepilot.route.OpenChargeMap
import com.evsuite.chargepilot.route.OpenMeteo
import com.evsuite.chargepilot.route.OrsDirections
import com.evsuite.chargepilot.route.OrsGeocode
import com.evsuite.chargepilot.route.RouteGeometry
import com.evsuite.chargepilot.route.RouteWeather
import com.evsuite.chargepilot.route.RouteWhatIf
import com.evsuite.chargepilot.route.RoutingCredentials
import com.evsuite.chargepilot.route.RoutingTransport
import com.evsuite.hardware.FirmwareInfo
import com.evsuite.hardware.saic.NavigationHandoff
import com.evsuite.hardware.saic.SaicCharging
import com.evsuite.hardware.saic.SaicNav
import com.evsuite.hardware.saic.SaicNavGuidance
import com.evsuite.hardware.telemetry.ChargeStopPlan
import com.evsuite.hardware.telemetry.EnergySnapshot
import com.evsuite.hardware.telemetry.EnergyTripHistoryStore
import com.evsuite.hardware.telemetry.PlanDrift
import com.evsuite.hardware.telemetry.KnownRoute
import com.evsuite.hardware.telemetry.KnownRouteStore
import com.evsuite.hardware.telemetry.SocRate
import com.evsuite.hardware.telemetry.SocRateEstimator
import com.evsuite.hardware.telemetry.model.SocConsumptionFitResult
import com.evsuite.hardware.telemetry.model.SocConsumptionFitter
import com.evsuite.hardware.telemetry.model.SocConsumptionModel
import java.io.File
import java.util.Locale
import java.util.concurrent.Executors
import kotlin.math.abs

/**
 * The sentence this whole project was described by: *do I need to charge on the way, and in how
 * many kilometres.*
 *
 * The arithmetic is [ChargeStopPlan] in EVHardware, where it is JVM-testable and has no idea a
 * network exists. This screen supplies its three inputs and nothing more: the charge now, the
 * charge spent per kilometre from the driver's own trips, and a route length.
 *
 * The route is the part the car will not give. CP-040 proved the head unit publishes a remaining
 * distance and nothing else — no shape, no elevation — so a route with a profile comes from
 * OpenRouteService with the driver's own key (CP-043, CP-047). At most three requests per plan:
 * one to turn what was typed into coordinates, one for the route, and — only when a stop is
 * needed and a charger key is configured — one for the chargers near where that stop falls
 * (CP-048). A long trip adds one for a toll-free road, one for a motorway-free road when it needs a
 * stop, and one for the weather when the driver switched it on (CP-103). All of them are driver
 * actions; nothing here is on a timer, because 2000 requests a
 * day is generous for a driver and an afternoon for a clock.
 *
 * Parked-only. It takes a keyboard, and the answer is a decision about a trip rather than
 * something to read at 110.
 */
class ChargeStopActivity : AppCompatActivity() {

    private lateinit var binding: ActivityChargeStopBinding

    /** Counts Navigate taps sent to the phone: a later one cancels the earlier one's follow-up. */
    private var assistantHandoffs = 0
    private val confirmHandler = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "chargepilot-charge-stop")
    }

    /** One per service: three separate allowances, and a shared counter would refuse the wrong call. */
    private val directions = RoutingTransport()
    private val geocode = RoutingTransport(OrsGeocode.quota())
    private val chargers = RoutingTransport(OpenChargeMap.quota())
    private val forecast = RoutingTransport(OpenMeteo.quota())

    private var recorder: TripRecordingService? = null
    private var bound = false

    /** The car confirmed guidance: [returnToDashboard] waits for the driver to come back. */
    private var finishOnReturn = false
    private var speedKmh: Float? = null
    private var speedObservedAtMs: Long? = null

    @Volatile
    private var snapshot: EnergySnapshot? = null

    @Volatile
    private var rate: SocRate? = null

    /**
     * CP-052's fit, in percent of charge per 100 km. Null until enough of the driver's own
     * road has been recorded to determine one.
     */
    @Volatile
    private var model: SocConsumptionModel? = null

    /** Roads this car drove before: one of them planned again is costed on what it cost. */
    @Volatile
    private var knownRoutes: List<KnownRoute> = emptyList()

    /** The place waiting for a location grant, so a granted prompt continues what was asked. */
    private var pending: OrsGeocode.Place? = null

    /** True while the receiver is being asked for a fix, so a second tap does not ask again. */
    private var locating = false

    private var message: String? = null

    /** The plan the handoff button would send, set by the render that offered it. */
    private var handoff: Handoff? = null

    /**
     * CP-058's plan, assembled by the render that offered the button and written down by the
     * tap. Null whenever the drive it describes could not be followed — no route, no rate, or a
     * stop with no charger found, which is a plan that already says it does not work.
     */
    private var followed: FollowedPlan.Values? = null

    /** CP-057: the roads the last plan brought back, and the one the plan on screen is about. */
    private var roads: Roads? = null
    private var chosen = 0

    private val gateExpiry = Runnable { render() }

    /**
     * The chosen destination, coming back from the screen that owns choosing one.
     *
     * A cancel is silence: the driver went to look and came back, and a plan they never asked
     * for would be three requests they did not spend.
     */
    private val destination = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val place = DestinationActivity.place(result.data) ?: return@registerForActivityResult
        binding.chooseDestinationAction.text =
            getString(R.string.charge_stop_action_destination_chosen, place.label)
        route(place)
    }

    private val locationPermission = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        val place = pending
        pending = null
        // The result map is not the answer: on this platform a permission from an already held
        // group can be granted without a prompt, and a coarse-only grant is a refusal of what
        // was asked for. What counts is whether fine location is held now.
        val granted = LocationSource.hasPrecise(this)
        ValidationProbe.record(ValidationQuestion.LOCATION_FALLBACK) {
            "permission result: fine=$granted, and the request " +
                if (place != null) "continues the route that asked for it" else "had nothing waiting"
        }
        when {
            place == null -> render()
            granted -> route(place)
            // A refusal — or a system that answered without ever showing a dialog, which this
            // head unit does when another permission in the LOCATION group is already held —
            // used to end here in silence. The driver tapped a destination and nothing at all
            // happened, which reads as a broken button rather than as a missing grant.
            else -> announce(getString(R.string.charge_stop_location_refused))
        }
    }

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            val value = (service as? TripRecordingService.LocalBinder)?.service ?: return
            recorder = value
            value.setListener(this@ChargeStopActivity) { latest ->
                snapshot = latest
                speedKmh = latest.speedKmh
                speedObservedAtMs = latest.timestampMs
                render()
            }
            snapshot = value.latest
            speedKmh = value.latest?.speedKmh
            speedObservedAtMs = value.latest?.timestampMs
            render()
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            recorder = null
            snapshot = null
            speedKmh = null
            speedObservedAtMs = null
            render()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityChargeStopBinding.inflate(layoutInflater)
        setContentView(binding.root)
        binding.chooseDestinationAction.setOnClickListener {
            // The drive of 2026-09-09 came back with "nothing at all happens and it loops back
            // to the destination window". This line is how the next bundle tells the two
            // readings apart: a driver reaching for guidance and hitting the chooser instead,
            // or a tap on the handoff that really did nothing. It fires only when a plan was
            // on screen — choosing a second destination before planning one is not the bug.
            if (handoff != null) {
                ValidationProbe.record(ValidationQuestion.NAVIGATION_HANDOFF) {
                    "the destination chooser was tapped while a plan and its handoff were on " +
                        "screen: the chooser reopens and no handoff is sent"
                }
            }
            destination.launch(DestinationActivity.intent(this))
        }
        binding.backAction.setOnClickListener { finish() }
        binding.navigateAction.setOnClickListener { navigate() }
        // Bound here rather than at the tap: the bind is asynchronous, and a driver who plans a
        // route and hands it over has given it the whole of that time to come up. Read-only
        // until the tap — nothing registers a listener on this screen.
        SaicNavGuidance.connect(applicationContext)
        // Two vehicle sessions came back with Q3 to Q8 and Q10 blank, and the bundle could not
        // say why: every one of them fires downstream of a route, and no route was ever asked
        // for. This line fires where the driver arrives, so the next bundle names what was
        // missing instead of being silent about it. Booleans only — never a key, never a place.
        ValidationProbe.record(ValidationQuestion.LOCATION_FALLBACK) {
            "charge-stop screen opened: fine=${LocationSource.hasPrecise(this)}" +
                ", fix=${LocationSource.lastKnown(this) != null}" +
                ", routing key=${RoutingCredentials.isConfigured(this)}" +
                ", charger key=${RoutingCredentials.isChargerConfigured(this)}"
        }
        worker.execute { loadRate() }
        render()
        // CP-062. This screen is no longer a page of its own: the driver asks for a destination
        // on the dashboard, and the plan for that destination is what opens. The chooser stays
        // in the top bar, so a second destination does not mean going back first.
        DestinationActivity.place(intent)?.let { place ->
            binding.chooseDestinationAction.text =
                getString(R.string.charge_stop_action_destination_chosen, place.label)
            // Before the route, not after it. A destination is already somewhere the map can
            // open at, and every path in [route] that returns before a route comes back — no
            // routing key, no fine grant, no fix — used to leave the screen with nothing to
            // send and the chooser as its only enabled control. The route replaces this
            // hand-off with the planned one as soon as there is one.
            renderUnplannedHandoff(place, R.string.charge_stop_navigate_planning)
            route(place)
        }
        if (savedInstanceState == null && intent.getBooleanExtra(EXTRA_CHOOSE_DESTINATION, false)) {
            destination.launch(DestinationActivity.intent(this))
        }
        if (savedInstanceState == null && intent.action == ACTION_NAVIGATE) {
            intent.getStringExtra(EXTRA_DESTINATION)?.trim()?.takeIf { it.isNotEmpty() }?.let(::navigateTo)
        }
    }

    /**
     * Another app's Navigate (an EVTasker rule): no plan, the destination goes straight to the map
     * the Navigate button would pick, MG4Link or MG4 Navigator. "lat,lon" is used as is; any other
     * text is geocoded and the best answer taken, since nobody is there to choose among them.
     */
    private fun navigateTo(text: String) {
        val point = text.split(',').takeIf { it.size == 2 }?.let { (lat, lon) ->
            val latitude = lat.trim().toDoubleOrNull()
            val longitude = lon.trim().toDoubleOrNull()
            if (latitude != null && longitude != null && latitude in -90.0..90.0 && longitude in -180.0..180.0) {
                OrsGeocode.Place(text, longitude, latitude)
            } else {
                null
            }
        }
        ValidationProbe.record(ValidationQuestion.NAVIGATION_HANDOFF) {
            "navigate asked by another app: ${if (point != null) "point" else "address, geocoded here"}"
        }
        if (point != null) return handOffUnplanned(point)
        val credentials = RoutingCredentials.read(this)
            ?: return announce(getString(R.string.charge_stop_not_configured))
        val near = LocationSource.lastKnown(this)
        announce(getString(R.string.charge_stop_searching))
        worker.execute {
            val result = geocode.get(credentials, OrsGeocode.PATH, OrsGeocode.query(text, near))
            val place = (result as? RoutingTransport.Result.Ok)?.let { OrsGeocode.parse(it.body).firstOrNull() }
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                if (place != null) handOffUnplanned(place) else announce(getString(R.string.charge_stop_no_results))
            }
        }
    }

    private fun handOffUnplanned(place: OrsGeocode.Place) {
        binding.chooseDestinationAction.text = getString(R.string.charge_stop_action_destination_chosen, place.label)
        renderUnplannedHandoff(place)
        navigate()
    }

    override fun onStart() {
        super.onStart()
        bound = bindService(
            Intent(this, TripRecordingService::class.java),
            connection,
            Context.BIND_AUTO_CREATE,
        )
        render()
    }

    override fun onRestart() {
        super.onRestart()
        if (finishOnReturn) finish()
    }

    override fun onStop() {
        recorder?.clearListener(this)
        recorder = null
        binding.root.removeCallbacks(gateExpiry)
        if (bound) unbindService(connection)
        bound = false
        snapshot = null
        speedKmh = null
        speedObservedAtMs = null
        super.onStop()
    }

    override fun onDestroy() {
        confirmHandler.removeCallbacksAndMessages(null)
        worker.shutdownNow()
        super.onDestroy()
    }

    /** The rate this driver has actually spent; the vehicle's own range when there are no trips. */
    private fun loadRate() {
        val generation = FirmwareInfo.getGeneration()
        val trips = runCatching {
            EnergyTripHistoryStore(File(filesDir, HISTORY_FILE)).read()
        }.getOrDefault(emptyList())
        rate = SocRateEstimator.fromTrips(trips.map { it.summary }, generation)
        knownRoutes = KnownRouteStore(File(filesDir, KnownRouteStore.FILE_NAME)).read()
        // Fitted from the charge gauge and the speed, because this car publishes no battery
        // power and the kWh model therefore never trains on it (CP-052). Refitted on each
        // load rather than stored: it is a few thousand samples of arithmetic on a worker
        // thread, and a cache would only add a way for the two to disagree.
        val fitter = SocConsumptionFitter()
        val fit = fitter.fit(trips, generation)
        model = (fit as? SocConsumptionFitResult.Ready)?.model
        ValidationProbe.record(ValidationQuestion.SOC_SEGMENTS) {
            val head = "trips=${trips.size} samples=${trips.sumOf { it.samples?.size ?: 0 }} " +
                "rate=${rate?.let { r -> probeFormat(r.percentPerKm, "%.3f") + " %/km" } ?: "none"}"
            when (fit) {
                is SocConsumptionFitResult.Ready -> fit.model.let { m ->
                    "$head fit=ready segments=${m.segmentCount} " +
                        "speed=${probeFormat(m.envelope.minSpeedKmh, "%.0f")}..${
                            probeFormat(m.envelope.maxSpeedKmh, "%.0f")} km/h " +
                        "temp=${probeFormat(m.envelope.minOutsideTempCelsius, "%.0f")}..${
                            probeFormat(m.envelope.maxOutsideTempCelsius, "%.0f")} C " +
                        "rmse=${probeFormat(m.residualRmsePercentPer100Km, "%.2f")} %/100 km"
                }
                // The reason code alone cannot say which gate refused, and the two ask the
                // driver for opposite things (CP-052). Evaluated here, inside the probe
                // lambda, so the second collection pass costs nothing unless armed.
                is SocConsumptionFitResult.Unavailable ->
                    "$head fit=unavailable(${fit.reason}) ${fitter.describe(trips, generation)}"
            }
        }
    }

    private fun route(place: OrsGeocode.Place) {
        val credentials = RoutingCredentials.read(this) ?: run {
            announce(getString(R.string.charge_stop_not_configured))
            return
        }
        if (!LocationSource.hasPrecise(this)) {
            ValidationProbe.record(ValidationQuestion.LOCATION_FALLBACK) {
                "route asked without a fine grant: the prompt is being requested"
            }
            pending = place
            locationPermission.launch(
                arrayOf(
                    Manifest.permission.ACCESS_FINE_LOCATION,
                    Manifest.permission.ACCESS_COARSE_LOCATION,
                )
            )
            return
        }
        val cached = LocationSource.lastKnown(this)
        if (cached != null) {
            ValidationProbe.record(ValidationQuestion.LOCATION_FALLBACK) {
                // Age and altitude, never the position itself: this file leaves the car.
                "fix held: age=${cached.ageMs / 1000}s altitude=${cached.altitudeMetres != null}"
            }
            routeFrom(place, credentials, cached)
            return
        }
        // One request at a time. The 2026-09-07 session recorded fifteen refusals in eighteen
        // seconds — a driver tapping a screen that had told them nothing was happening.
        if (locating) return
        locating = true
        ValidationProbe.record(ValidationQuestion.LOCATION_FALLBACK) {
            "no cached fix within ${LocationSource.MAX_AGE_MS / 1000}s: the GPS is being asked"
        }
        announce(getString(R.string.charge_stop_locating))
        LocationSource.requestCurrent(this) { fix ->
            locating = false
            if (isFinishing || isDestroyed) return@requestCurrent
            ValidationProbe.record(ValidationQuestion.LOCATION_FALLBACK) {
                fix?.let {
                    "fix from the receiver: age=${it.ageMs / 1000}s " +
                        "altitude=${it.altitudeMetres != null}"
                } ?: "nothing after ${LocationSource.FIX_TIMEOUT_MS / 1000}s of receiver: refused"
            }
            if (fix == null) announce(getString(R.string.charge_stop_no_position))
            else routeFrom(place, credentials, fix)
        }
    }

    /** The route itself, once there is somewhere to start from. */
    private fun routeFrom(
        place: OrsGeocode.Place,
        credentials: RoutingCredentials.Values,
        origin: LocationSource.Fix,
    ) {
        val socPercent = currentSoc()
        // The driver's own figures (CP-054), read on the main thread because they are four
        // numbers in a preferences file and the worker below must not race the settings screen.
        val settings = settingsFor(place)
        val effective = rate ?: SocRateEstimator.fromVehicleRange(
            socPercent,
            currentRange(),
        )
        announce(getString(R.string.charge_stop_routing))
        worker.execute {
            val from = OrsDirections.Point(origin.longitude, origin.latitude, origin.altitudeMetres)
            val to = OrsDirections.Point(place.longitude, place.latitude, null)
            // ORS serves alternatives under 100 km and refuses the *whole* request past it
            // (error 2004). A destination further than that as the crow flies is a road longer
            // than that, so the second road is not asked for at all: one request, not a refused
            // one and a retry.
            val offered = RouteGeometry.distanceKm(from, to) <= ALTERNATIVES_MAX_KM
            val asked = directions.post(
                credentials,
                OrsDirections.PATH,
                OrsDirections.requestBody(from, to, alternatives = if (offered) ALTERNATIVES else 0),
            )
            // Closer than that and still refused: the road itself is longer than the crow flies.
            // Asked again without them, the same trip routes: the long trip is the one this screen
            // least affords to lose.
            val retried = offered && asked is RoutingTransport.Result.Refused &&
                asked.reason == RoutingTransport.Reason.SERVER_REJECTED
            val result = if (retried) {
                directions.post(credentials, OrsDirections.PATH, OrsDirections.requestBody(from, to))
            } else {
                asked
            }
            val routes = (result as? RoutingTransport.Result.Ok)
                ?.let { OrsDirections.parse(it.body) }.orEmpty()
            val route = routes.firstOrNull()
            ValidationProbe.record(ValidationQuestion.ROUTE_ALTERNATIVES) {
                "asked alternatives=${if (offered) ALTERNATIVES else 0}" +
                    (if (offered) "" else ", not offered past $ALTERNATIVES_MAX_KM km") +
                    (if (retried) ", refused and asked again without them" else "") + ", " +
                    when (result) {
                    is RoutingTransport.Result.Ok ->
                        "answered ${result.body.length} chars, parsed ${routes.size} route(s)"
                    is RoutingTransport.Result.Refused -> "refused(${result.reason})"
                }
            }
            ValidationProbe.record(ValidationQuestion.ROUTE_SECTIONS) {
                route?.let { r ->
                    "route ${probeFormat(r.distanceKm, "%.1f")} km in " +
                        "${probeFormat(r.durationMinutes, "%.0f")} min, ${r.sections.size} section(s): " +
                        r.sections.take(VALIDATION_SECTIONS).joinToString(" | ") { section ->
                            "${section.road ?: "unnamed"} ${probeFormat(section.distanceKm, "%.1f")} km " +
                                "@${section.impliedSpeedKmh?.let { v -> probeFormat(v, "%.0f") } ?: "?"}"
                        }
                } ?: "no route parsed"
            }
            if (route == null) {
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    roads = null
                    render(place, null, null, null, emptyList(), null, null, 0, 0.0, null)
                    announce(
                        if (result is RoutingTransport.Result.Refused) routingRefusal(result)
                        else getString(R.string.charge_stop_no_route)
                    )
                }
                return@execute
            }
            // One forecast for every road: they leave now, for the same place (CP-103).
            val asksWeather = OpenMeteo.enabled(this)
            val air = Air(if (asksWeather) weather(route) else null, System.currentTimeMillis(), asksWeather)
            val planned = road(Road.Kind.PLANNED, route, socPercent, effective, settings, null, air)
            val second = routes.getOrNull(1)?.let {
                road(Road.Kind.SECOND, it, socPercent, effective, settings, route, air)
            }
            // Too long for ORS to offer a second road: the toll-free one is asked for instead. The
            // same road coming back is an answer too, that this trip has no toll to avoid.
            val noSecond = !offered || retried
            val tollFree = if (noSecond) avoiding(credentials, origin, place, tolls = true) else null
            val noToll = tollFree != null && sameRoad(tollFree, route)
            val tollFreeRoad = tollFree?.takeIf { !noToll }?.let {
                road(Road.Kind.TOLL_FREE, it, socPercent, effective, settings, route, air)
            }
            // CP-057's motorway-free row. It is worth the driver's quota only when the planned road
            // needs a stop and this one might not: an hour of departmental roads to arrive with the same charge is not a choice.
            val needsStop = planned.chain.legs.firstOrNull()?.plan is ChargeStopPlan.Plan.Stop
            val motorwayFree = if (needsStop) {
                avoiding(credentials, origin, place, tolls = false)?.let {
                    road(Road.Kind.MOTORWAY_FREE, it, socPercent, effective, settings, route, air)
                }
            } else {
                null
            }
            val found = Roads(
                place = place,
                list = listOfNotNull(planned, second, tollFreeRoad, motorwayFree),
                requests = (if (retried) 2 else 1) + (if (noSecond) 1 else 0) + (if (needsStop) 1 else 0),
                tollFree = when {
                    !noSecond -> TollFree.NOT_ASKED
                    tollFree == null -> TollFree.NO_ANSWER
                    noToll -> TollFree.SAME_ROAD
                    else -> TollFree.LISTED
                },
                air = air,
            )
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                roads = found
                chosen = 0
            }
            planOn(found, 0, socPercent, effective, settings)
        }
    }

    /**
     * Picks another of [roads] and plans the trip on it, parked only, like every control here.
     *
     * The whole plan follows the road: stops, chargers, the speed what-if and the hand-off. A
     * road chosen but handed over as the one before it is the bug this replaces — every figure
     * on screen would have been about a trip the car was not sent on.
     */
    private fun choose(index: Int) {
        val found = roads ?: return
        if (index == chosen || index !in found.list.indices) return
        if (ParkedDeletionPolicy.gate(speedKmh, speedObservedAtMs, System.currentTimeMillis()) !=
            ParkedDeletionGate.PARKED
        ) {
            return
        }
        chosen = index
        ValidationProbe.record(ValidationQuestion.ROUTE_ALTERNATIVES) {
            "driver chose road ${index + 1} of ${found.list.size}: ${found.list[index].kind}"
        }
        val socPercent = currentSoc()
        val settings = settingsFor(found.place)
        val effective = rate ?: SocRateEstimator.fromVehicleRange(
            socPercent,
            currentRange(),
        )
        announce(getString(R.string.charge_stop_routing))
        worker.execute { planOn(found, index, socPercent, effective, settings) }
    }

    /** The driver's figures, with the reserve that goes with where this trip ends. */
    private fun settingsFor(place: OrsGeocode.Place): VehicleSettings.Values =
        VehicleSettings.read(this).arrivingAt(DestinationFavorites.isHome(this, place))

    /** One road, chained like the planned one so every row answers the same question. */
    private fun road(
        kind: Road.Kind,
        route: OrsDirections.Route,
        socPercent: Double?,
        rate: SocRate?,
        settings: VehicleSettings.Values,
        planned: OrsDirections.Route?,
        air: Air,
    ): Road {
        val price = price(route, rate, settings, air)
        val chain = ChargeStopPlan.chain(
            socPercent,
            route.distanceKm,
            price.rate,
            settings.reservePercent,
            price.grade,
            settings.departurePercent,
            stopReservePercent = settings.stopReservePercent,
            curve = price.curve,
        )
        return Road(
            kind = kind,
            route = route,
            chain = chain,
            time = RoadTime.of(
                route.durationMinutes,
                chain,
                settings.stopReservePercent,
                settings.departurePercent,
                LocalBatteryLearning.latest?.charge?.charges.orEmpty(),
                price.weather?.meanTempC ?: snapshot?.outsideTempCelsius?.toDouble(),
                Mg4Variant.of(settings.usableCapacityKwhWhenNew, null),
                settings.pack.effectiveUsableKwh,
            ),
            versus = planned?.let { RouteWhatIf.alternative(it, route, rate, settings.pack) },
        )
    }

    /** The plan on one road: its stops, their chargers, its what-if and its hand-off. */
    private fun planOn(
        found: Roads,
        index: Int,
        socPercent: Double?,
        effective: SocRate?,
        settings: VehicleSettings.Values,
    ) {
        val route = found.list[index].route
        val price = price(route, effective, settings, found.air)
        val effective = price.rate
        // The road ahead, which is the only elevation a forecast can use: CP-031 refused
        // the altitude behind the car and that refusal stands.
        val grade = price.grade
        // CP-062: the whole trip, leg by leg. `of` still answers about one charge and is what
        // the comparison rows and the drift companion read; this screen is about the trip.
        val chain = ChargeStopPlan.chain(
            socPercent,
            route.distanceKm,
            effective,
            settings.reservePercent,
            grade,
            settings.departurePercent,
            stopReservePercent = settings.stopReservePercent,
            curve = price.curve,
        )
        // The leg being driven now. Every figure that predates CP-062 — the charger card, the
        // comparison, the hand-off, the drift — is about that leg and reads it here.
        val stop = chain.legs.firstOrNull()?.plan as? ChargeStopPlan.Plan.Stop
        val stops = chain.stops
        // One search per stop, and the count is known before the first is spent: the
        // allowance is the driver's (CP-062 rule 7).
        ValidationProbe.record(ValidationQuestion.CHARGERS) {
            "${stops.size} stop(s) planned: ${stops.size} charger search(es) about to be spent"
        }
        val chargers = stops.map { leg -> findCharger(route, leg, price, settings) }
        // Arithmetic over what already came back — no second request, and on the worker
        // thread the route arrived on.
        val whatIf = RouteWhatIf.slower(
            route.sections,
            model,
            snapshot?.outsideTempCelsius?.toDouble(),
            // Only a plan that has a stop can have it removed. Without the guard the
            // headline would announce a stop avoided on a route that never had one.
        ) { saved ->
            stop != null &&
                ChargeStopHandoff.removesStop(
                    socPercent, saved, route.distanceKm, effective,
                    settings.reservePercent, grade,
                )
        }
        ValidationProbe.record(ValidationQuestion.WHAT_IF) {
            val body = when (whatIf) {
                is RouteWhatIf.Result.Unavailable -> "unavailable(${whatIf.reason})"
                is RouteWhatIf.Result.Ready -> "ready rows=${whatIf.options.size} " +
                    "headline=${whatIf.headline?.speedKmh?.toString() ?: "none"} " +
                    whatIf.options.joinToString(" | ") { option ->
                        "${option.speedKmh}: ${probeFormat(option.affectedKm, "%.0f")} km " +
                            "${probeFormat(option.delayMinutes, "%.0f")} min " +
                            "${probeFormat(option.savedPercentLow, "%.1f")}..${
                                probeFormat(option.savedPercentHigh, "%.1f")} %"
                    }
            }
            "road ${index + 1}: $body | second road=" +
                (found.list.firstOrNull { it.kind == Road.Kind.SECOND }?.route?.viaLabel ?: "none")
        }
        val chargeLimitPercent = SaicCharging.chargeLimitPercent()
        runOnUiThread {
            if (isFinishing || isDestroyed || roads !== found || chosen != index) {
                return@runOnUiThread
            }
            render(
                found.place, route, chain, price, chargers, whatIf,
                found, index,
                settings.departurePercent,
                chargeLimitPercent,
            )
            announce(getString(R.string.charge_stop_ready))
        }
    }

    /**
     * The same trip on roads without tolls ([tolls]), or without motorways, planned but not
     * searched for chargers.
     *
     * One ORS request and no Open Charge Map request: what makes this row a choice is whether it
     * needs a stop at all, and [ChargeStopPlan] answers that from the distance alone. Finding a
     * charger for a road the driver has not picked would spend a second allowance on a row they
     * are about to dismiss.
     *
     * A refusal here is not a refusal of the plan. The two motorway rows stand on their own and
     * this one is simply absent, with a line saying so.
     */
    private fun avoiding(
        credentials: RoutingCredentials.Values,
        origin: LocationSource.Fix,
        place: OrsGeocode.Place,
        tolls: Boolean,
    ): OrsDirections.Route? {
        val body = OrsDirections.requestBody(
            OrsDirections.Point(origin.longitude, origin.latitude, origin.altitudeMetres),
            OrsDirections.Point(place.longitude, place.latitude, null),
            avoidMotorways = !tolls,
            avoidTolls = tolls,
        )
        val result = directions.post(credentials, OrsDirections.PATH, body)
        val road = (result as? RoutingTransport.Result.Ok)
            ?.let { OrsDirections.parse(it.body) }?.firstOrNull()
        ValidationProbe.record(ValidationQuestion.ROUTE_ALTERNATIVES) {
            (if (tolls) "toll-free road: " else "motorway-free road: ") + when {
                result is RoutingTransport.Result.Refused -> "refused(${result.reason})"
                road == null -> "answered, nothing parsed"
                else -> "${probeFormat(road.distanceKm, "%.1f")} km in " +
                    "${probeFormat(road.durationMinutes, "%.0f")} min via ${road.viaLabel ?: "?"}"
            }
        }
        return road
    }

    /**
     * The last charger reachable before the reserve floor, on the worker thread that already
     * has the route.
     *
     * Only the stretch of road where a stop could fall is sent — [OpenChargeMap.WINDOW_KM] of it
     * — and never the trip. The charger service has no business knowing where the driver started
     * or where they are going, and CP-048 is where that boundary is argued.
     *
     * The leg, not the route: the window stops at the leg it belongs to and so does the arrival
     * charge, which counts from the charge that leg starts with. A charger found for a later leg
     * is a charger hundreds of kilometres from the stop it would be shown against (CP-062 rule 6).
     */
    private fun findCharger(
        route: OrsDirections.Route,
        leg: ChargeStopPlan.Leg,
        price: RoadPrice,
        settings: VehicleSettings.Values,
    ): Found? {
        val afterKm = leg.endKm
        val credentials = RoutingCredentials.readCharger(this) ?: run {
            ValidationProbe.record(ValidationQuestion.CHARGERS) { "no charger key configured" }
            return null
        }
        val curve = price.curve
        val rate = price.rate?.let { ChargeStopPlan.effectiveRate(it, route.distanceKm, price.grade) }
        val reachKm = if (curve != null && rate != null) {
            ChargeStopPlan.reachKm(curve, leg.startKm, leg.startPercent - Found.FALLBACK_RESERVE_PERCENT, rate)
                .coerceAtLeast(afterKm)
        } else {
            Found.reachKm(leg.startKm, afterKm, leg.startPercent, settings.stopReservePercent)
        }
        val before = search(
            route, (afterKm - OpenChargeMap.WINDOW_KM).coerceAtLeast(leg.startKm), afterKm, credentials, settings,
        ) ?: return null
        // The stop may be broken or taken: the road just after it is asked about too, as far as
        // the margin kept for that would carry the car, and never up to the destination itself.
        val afterEndKm = reachKm.coerceAtMost(route.distanceKm - OpenChargeMap.CORRIDOR_KM)
        val after = if (before.isEmpty()) emptyList()
        else search(route, afterKm, afterEndKm, credentials, settings).orEmpty()
        val candidates = (before + after).distinct().mapNotNull { charger ->
            val alongKm = RouteGeometry.distanceAlongKm(
                route.points,
                charger.longitude,
                charger.latitude,
                OpenChargeMap.CORRIDOR_KM,
            ) ?: return@mapNotNull null
            if (alongKm <= leg.startKm) return@mapNotNull null
            val arrival = if (curve != null) {
                (leg.startPercent - (curve.at(alongKm) - curve.at(leg.startKm)))
                    .takeIf { it >= Found.FALLBACK_RESERVE_PERCENT }
            } else {
                (ChargeStopPlan.of(
                    leg.startPercent,
                    alongKm - leg.startKm,
                    rate,
                    Found.FALLBACK_RESERVE_PERCENT,
                ) as? ChargeStopPlan.Plan.NoStop)?.arrivalPercent
            }
            Found(charger, alongKm, arrival)
        }
        // The last one before the floor, not the nearest: the nearest wastes the range the
        // car still has, and this is the one the ticket asked for.
        return Found.choose(candidates, afterKm, reachKm)
    }

    /** The usable chargers along one stretch of [route]; null when nothing could be asked. */
    private fun search(
        route: OrsDirections.Route,
        fromKm: Double,
        toKm: Double,
        credentials: RoutingCredentials.Values,
        settings: VehicleSettings.Values,
    ): List<OpenChargeMap.Charger>? {
        val window = RouteGeometry.window(
            route.points,
            fromKm,
            toKm,
        )
        if (window.size < 2) {
            ValidationProbe.record(ValidationQuestion.CHARGERS) {
                "the window up to km ${probeFormat(toKm, "%.0f")} held ${window.size} route point(s): no search"
            }
            return null
        }
        val result = chargers.get(credentials, OpenChargeMap.PATH, OpenChargeMap.query(window))
        val body = (result as? RoutingTransport.Result.Ok)?.body ?: run {
            ValidationProbe.record(ValidationQuestion.CHARGERS) {
                "search refused(${(result as? RoutingTransport.Result.Refused)?.reason})"
            }
            return null
        }
        val found = OpenChargeMap.parse(body, settings.minChargerPowerKw)
        ValidationProbe.record(ValidationQuestion.CHARGERS) {
            val powers = found.mapNotNull { it.powerKw }
            "window ends at km ${probeFormat(toKm, "%.0f")}, " +
                "min ${probeFormat(settings.minChargerPowerKw, "%.0f")} kW: " +
                "${found.size} charger(s), power " +
                (powers.minOrNull()?.let { low ->
                    "${probeFormat(low, "%.0f")}..${probeFormat(powers.max(), "%.0f")} kW"
                } ?: "unpublished") +
                ", operational=${found.count { it.operational == true }}"
        }
        return found
    }

    private fun render(
        place: OrsGeocode.Place,
        route: OrsDirections.Route?,
        chain: ChargeStopPlan.Chain?,
        price: RoadPrice?,
        chargers: List<Found?>,
        whatIf: RouteWhatIf.Result?,
        found: Roads?,
        index: Int,
        departurePercent: Double,
        chargeLimitPercent: Int?,
    ) {
        val plan = chain?.legs?.firstOrNull()?.plan
        val charger = chargers.firstOrNull()
        if (route == null || chain == null || plan == null) {
            binding.planCard.visibility = View.GONE
            binding.chargeStopAttribution.visibility = View.GONE
            binding.chargerPlace.visibility = View.GONE
            binding.chargerSource.visibility = View.GONE
            binding.routeWhatIf.visibility = View.GONE
            binding.routeChoices.visibility = View.GONE
            binding.roadChoiceActions.visibility = View.GONE
            renderUnplannedHandoff(place)
            return
        }
        binding.planCard.visibility = View.VISIBLE
        binding.chargeStopPlan.text = headlined(planText(chain, chargers, departurePercent))
        renderStrip(route, chain)

        val detail = getString(
            R.string.charge_stop_detail,
            place.label,
            format(route.distanceKm, "%.1f"),
            route.durationMinutes.toInt(),
            route.ascentMetres?.let { format(it, "%.0f") } ?: getString(R.string.value_unavailable),
            route.descentMetres?.let { format(it, "%.0f") } ?: getString(R.string.value_unavailable),
            price?.rate?.let { format(it.percentPerKm, "%.3f") } ?: getString(R.string.value_unavailable),
        )
        // Its own line, and only when there is a profile: no line at all says "not known",
        // where a zero would say "flat road".
        val gradeLine = price?.grade?.let {
            getString(
                R.string.charge_stop_grade,
                format(it.percent, "%+.1f"),
                format(it.uncertaintyPercent, "%.1f"),
            )
        }
        val knownLine = price?.drives?.takeIf { it > 0 }?.let { getString(R.string.charge_stop_known, it) }
        val chargeLimitLine = ChargeLimitAdvice.of(
            usesDepartureCharge = chain.stops.isNotEmpty(),
            departurePercent = departurePercent,
            limitPercent = chargeLimitPercent,
        )?.let {
            getString(
                R.string.charge_stop_limit_advice,
                it.limitPercent,
                format(it.departurePercent, "%.0f"),
            )
        }
        binding.chargeStopDetail.text =
            listOfNotNull(chargeLimitLine, detail, gradeLine, knownLine, weatherLine(price, found))
                .joinToString("\n")

        renderCharger(plan, chargers)
        renderWhatIf(whatIf)
        renderChoices(found, index, plan, charger, whatIf, chargers.size)
        renderHandoff(place, plan, chargers, route, price)

        // ORS routes are OpenStreetMap under ODbL. Showing this is the licence, not a courtesy.
        binding.chargeStopAttribution.visibility =
            if (route.attribution == null) View.GONE else View.VISIBLE
        binding.chargeStopAttribution.text = route.attribution
    }

    /**
     * The charge the plan starts from. Debug builds only may be handed one by
     * `mise run charge-stop-preview`: the emulator publishes no charge, so without it no plan
     * could ever be seen there.
     */
    /**
     * The rate this road is planned with, section by section at ORS's speeds and today's outside
     * temperature: the driver's fit where it holds, else the larger of [base] and the physics
     * ([PhysicsConsumption]). Without a temperature, [base] as before.
     */
    private fun routeRate(
        route: OrsDirections.Route,
        base: SocRate?,
        settings: VehicleSettings.Values,
        air: Air,
    ): SocRate? {
        val variant = Mg4Variant.of(settings.usableCapacityKwhWhenNew, null)
        val weather = RoadPricing.weather(route, outsideTemp(), variant, air.weather, air.departMs)
        val temp = weather?.meanTempC ?: outsideTemp() ?: return base
        val parts = route.sections.filter { it.distanceKm > 0.0 && it.durationMinutes > 0.0 }
            .map { it.distanceKm to it.distanceKm / (it.durationMinutes / 60.0) }
            .ifEmpty {
                if (route.durationMinutes > 0.0) listOf(route.distanceKm to route.distanceKm / (route.durationMinutes / 60.0))
                else emptyList()
            }
        val km = parts.sumOf { it.first }.takeIf { it > 0.0 } ?: return base
        val fit = model
        val modelPercent = fit?.let { m ->
            // The fit knows speed and cold; the wind and the rain are the forecast's to add.
            parts.map { (d, v) -> m.predict(v, temp).value?.times(d) ?: return@let null }.sum() / km *
                (weather?.windAndRain ?: 1.0)
        }
        val physics = weather?.kwhPer100Km ?: parts.map { (d, v) -> PhysicsConsumption.kwhPer100Km(variant, v, temp)?.times(d) ?: return base }
            .sum() / km
        val chosen = PhysicsConsumption.routeRate(base, modelPercent, physics, settings.pack.effectiveUsableKwh)
        ValidationProbe.record(ValidationQuestion.SOC_SEGMENTS) {
            "route rate: ${probeFormat(route.distanceKm, "%.0f")} km at ${probeFormat(temp, "%.0f")} C " +
                "base=${base?.let { probeFormat(it.percentPerKm, "%.3f") } ?: "none"} " +
                "fit=${modelPercent?.let { probeFormat(it / 100.0, "%.3f") } ?: "none"} " +
                "wind=${weather?.let { probeFormat(it.windAndRain, "%.2f") } ?: "none"} " +
                "physics=${probeFormat(physics / settings.pack.effectiveUsableKwh, "%.3f")} " +
                "chosen=${chosen?.let { probeFormat(it.percentPerKm, "%.3f") } ?: "none"} %/km"
        }
        return chosen
    }

    /** [routeRate] with the climb and the past drives of this road, and where the charge goes. */
    private fun price(
        route: OrsDirections.Route,
        base: SocRate?,
        settings: VehicleSettings.Values,
        air: Air,
    ): RoadPrice =
        RoadPricing.price(
            route,
            routeRate(route, base, settings, air),
            outsideTemp(),
            Mg4Variant.of(settings.usableCapacityKwhWhenNew, null),
            settings.pack,
            knownRoutes,
            model?.thermalPercentPer100KmPerDegree ?: 0.0,
            air.weather,
            air.departMs,
        )

    private fun outsideTemp(): Double? = snapshot?.outsideTempCelsius?.toDouble()?.takeIf { it.isFinite() }

    /** The forecast along [route], or null: a plan is never refused for want of one. */
    private fun weather(route: OrsDirections.Route): RouteWeather? {
        val result = forecast.get(OpenMeteo.SERVICE, OpenMeteo.PATH, OpenMeteo.query(route))
        return (result as? RoutingTransport.Result.Ok)?.let { OpenMeteo.parse(it.body) }
    }

    /** What the forecast did to the plan, with its source: CC BY 4.0 asks for the name. */
    private fun weatherLine(price: RoadPrice?, found: Roads?): String? {
        if (found == null || !found.air.asked) return null
        val weather = price?.weather ?: return getString(R.string.charge_stop_weather_absent)
        return getString(
            R.string.charge_stop_weather,
            format(weather.minTempC, "%.0f"),
            format(weather.maxTempC, "%.0f"),
            format((weather.windAndRain - 1.0) * 100.0, "%+.0f"),
        )
    }

    /** Within a hundredth of the same length and time: the router had nothing to avoid. */
    private fun sameRoad(a: OrsDirections.Route, b: OrsDirections.Route): Boolean =
        abs(a.distanceKm - b.distanceKm) <= b.distanceKm / 100.0 &&
            abs(a.durationMinutes - b.durationMinutes) <= b.durationMinutes / 100.0

    private fun currentSoc(): Double? = snapshot?.socPercent?.toDouble() ?: preview(EXTRA_PREVIEW_SOC)

    /** The car's range, or in a debug preview the one handed in with the charge. */
    private fun currentRange(): Double? = snapshot?.rangeKm?.toDouble() ?: preview(EXTRA_PREVIEW_RANGE)

    private fun preview(extra: String): Double? = intent.getDoubleExtra(extra, Double.NaN)
        .takeIf { !it.isNaN() && (applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0 }

    /** A card's first line at title size: what the card answers, then its details. */
    private fun headlined(text: String): CharSequence {
        val end = text.indexOf('\n').takeIf { it > 0 } ?: text.length
        return SpannableString(text).apply {
            setSpan(
                AbsoluteSizeSpan(resources.getDimensionPixelSize(R.dimen.text_title)),
                0, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
            )
        }
    }

    /**
     * The same plan, drawn: each leg the plan answered as a filled stretch of the road, each stop
     * with its band, the charge now at the start and on arrival at the end. A refused leg is left
     * as empty track, which is what "not planned past here" looks like.
     */
    private fun renderStrip(route: OrsDirections.Route, chain: ChargeStopPlan.Chain) {
        binding.planStrip.show(
            route.distanceKm,
            chain.legs.filter { it.plan !is ChargeStopPlan.Plan.Refused }.map { leg ->
                TripStripView.Leg(
                    leg.startKm,
                    leg.endKm,
                    (leg.plan as? ChargeStopPlan.Plan.Stop)?.bandKm,
                )
            },
            chain.legs.firstOrNull()?.takeIf { it.plan !is ChargeStopPlan.Plan.Refused }?.startPercent,
            chain.arrival?.arrivalPercent,
        )
    }

    /**
     * The plan in words: one line where one charge covers the road, a line per leg where it does
     * not.
     *
     * Each stop carries the band of its own leg, not of the whole trip — that is the arithmetic
     * CP-062 changed, and it is why Auzielle → Paris says something now. The charge beside a stop
     * is the one the driver declared they leave with, never a modelled curve, and the last line is
     * either the arrival or the refusal of that last leg alone: a chain whose first legs are
     * usable is still the thing someone leaving now acts on.
     */
    private fun planText(
        chain: ChargeStopPlan.Chain,
        chargers: List<Found?>,
        departurePercent: Double,
    ): String {
        val stops = chain.stops
        if (stops.isEmpty()) return legLine(chain.legs.first().plan)
        val lines = ArrayList<String>()
        lines += getString(R.string.charge_stop_chain_stops, stops.size)
        stops.forEachIndexed { index, leg ->
            val stop = leg.plan as ChargeStopPlan.Plan.Stop
            val line = getString(
                R.string.charge_stop_chain_stop,
                index + 1,
                format(leg.endKm, "%.0f"),
                format(stop.bandKm, "%.0f"),
                format(departurePercent, "%.0f"),
            )
            // This leg's charger or none at all: a name borrowed from another leg would sit
            // hundreds of kilometres from the stop it is written under (CP-062 rule 6).
            // The first stop's charger has its own card under the plan; repeating it here put
            // the same long line on screen twice.
            val named = chargers.getOrNull(index)?.takeIf { index > 0 }?.let {
                chargerLine(it) + "\n  " + fallbackLine(it)
            }
            lines += listOfNotNull(line, named?.let { "  $it" }).joinToString("\n")
        }
        val tail = chain.arrival?.let {
            getString(
                R.string.charge_stop_chain_arrival,
                format(it.arrivalPercent, "%.0f"),
                format(it.marginPercent, "%.0f"),
            )
        } ?: chain.refusal?.let {
            getString(R.string.charge_stop_chain_refused, refused(it))
        }
        return (lines + listOfNotNull(tail)).joinToString("\n")
    }

    /** One leg on its own terms, which is what a trip of one leg has to say. */
    private fun legLine(plan: ChargeStopPlan.Plan): String = when (plan) {
        is ChargeStopPlan.Plan.NoStop -> getString(
            R.string.charge_stop_plan_none,
            format(plan.arrivalPercent, "%.0f"),
            format(plan.marginPercent, "%.0f"),
        )
        is ChargeStopPlan.Plan.Stop -> getString(
            R.string.charge_stop_plan_stop,
            format(plan.afterKm, "%.0f"),
            format(plan.bandKm, "%.0f"),
        )
        is ChargeStopPlan.Plan.Refused -> refused(plan.reason)
    }

    /** Where to go if the stop is out of order, or that nothing is known to be in reach. */
    private fun fallbackLine(found: Found): String = found.fallback?.let {
        getString(
            R.string.charge_stop_charger_fallback,
            it.charger.name,
            format(it.alongKm - found.alongKm, "%.0f"),
            it.arrivalPercent?.let { left -> format(left, "%.0f") } ?: getString(R.string.value_unavailable),
        )
    } ?: getString(R.string.charge_stop_charger_no_fallback)

    private fun chargerLine(found: Found): String = getString(
        R.string.charge_stop_charger,
        found.charger.name,
        format(found.alongKm, "%.0f"),
        found.charger.powerKw?.let { format(it, "%.0f") } ?: getString(R.string.value_unavailable),
        found.charger.connectors.joinToString(", "),
    )

    /**
     * What driving differently would change, with its price attached.
     *
     * One card, and never a saving on its own: a row that said "saves 6 %" without the twenty
     * minutes it costs would be advice, and this screen does not give advice. The headline goes
     * first because it is the only line that changes a decision — everything under it is the
     * table it came from.
     */
    private fun renderWhatIf(whatIf: RouteWhatIf.Result?) {
        val lines = ArrayList<String>()
        when (whatIf) {
            null -> Unit
            is RouteWhatIf.Result.Unavailable -> lines.add(
                getString(
                    when (whatIf.reason) {
                        SpeedWhatIfUnavailable.MODEL_NOT_TRAINED ->
                            R.string.route_what_if_unavailable_model
                        SpeedWhatIfUnavailable.NO_REFERENCE_SPEED_IN_ENVELOPE ->
                            R.string.route_what_if_unavailable_envelope
                        SpeedWhatIfUnavailable.NO_MOTORWAY_PORTION ->
                            R.string.route_what_if_unavailable_road
                        // The remaining reasons are the post-trip comparison's, and reading
                        // them as a missing temperature is what they amount to here.
                        else -> R.string.route_what_if_unavailable_temperature
                    }
                )
            )
            // The headline — the speed that removes the stop — is the comparison card's row under
            // the chosen road; written here too, the same sentence sat on two cards at once.
            is RouteWhatIf.Result.Ready -> {
                whatIf.options.mapTo(lines) {
                    getString(
                        R.string.route_what_if_row,
                        it.speedKmh,
                        format(it.affectedKm, "%.0f"),
                        it.delayMinutes.toInt(),
                        format(it.savedPercentLow, "%+.1f"),
                        format(it.savedPercentHigh, "%+.1f"),
                    )
                }
            }
        }
        // CP-005: nothing here was measured, and the card says so under the figures rather
        // than repeating it on every row.
        if (whatIf is RouteWhatIf.Result.Ready) {
            lines.add(getString(R.string.route_what_if_source))
        }
        binding.routeWhatIf.visibility = if (lines.isEmpty()) View.GONE else View.VISIBLE
        binding.routeWhatIf.text = lines.joinToString("\n")
    }

    /**
     * Where to stop, and how much to trust it.
     *
     * A charger record is never rendered as a fact. Its provider and the date it was last
     * confirmed are on their own line under it, because a dataset is wrong the day it is
     * published and the driver is the one who finds out.
     */
    /**
     * The comparison, on one card: same destination, three ways to reach it.
     *
     * Everything on this screen already answered part of "how should I drive to Alès" — the
     * plan, the charging stop, the speed what-if, the motorway-free road — and the driver was
     * doing the comparison across four cards, in their head, parked, before setting off. The
     * comparison *is* the decision, so it gets stated rather than assembled by the reader.
     *
     * **Both figures on every row, or neither.** A row that showed a charge saved without the
     * time it costs would be advice, and this screen does not give advice. A row that cannot
     * produce both says which of them is missing and why.
     *
     * The request count is on the card because the allowance is the driver's, not this app's.
     */
    private fun renderChoices(
        found: Roads?,
        index: Int,
        plan: ChargeStopPlan.Plan,
        charger: Found?,
        whatIf: RouteWhatIf.Result?,
        chargerSearches: Int,
    ) {
        // Only a trip with a choice is worth a comparison: one road the car reaches on the charge
        // it already holds has one way of being driven and no trade to make.
        if (found == null || (found.list.size < 2 && plan !is ChargeStopPlan.Plan.Stop)) {
            binding.routeChoices.visibility = View.GONE
            binding.roadChoiceActions.visibility = View.GONE
            return
        }
        // Charging counted, or none of them: a road timed with its stops never beats one timed
        // without because of it.
        val timed = found.list.all { it.time != null }
        fun minutes(road: Road) = road.time?.minutes?.takeIf { timed } ?: road.route.durationMinutes
        val fastest = found.list.minOf(::minutes)
        // A road with no estimate is unknown, not equal to the routed one, so nothing is labelled.
        val saved = found.list.map { road ->
            if (road.kind == Road.Kind.PLANNED) 0.0..0.0
            else road.versus?.let { it.savedPercentLow..it.savedPercentHigh }
        }
        val thrifty = if (saved.any { it == null }) null else thriftiest(saved.filterNotNull())
        val lines = ArrayList<String>()
        lines += getString(R.string.route_choices_title)
        found.list.forEachIndexed { at, road ->
            val head = roadHead(road, minutes(road) - fastest).let {
                if (at == thrifty) getString(R.string.route_choices_thriftiest, it) else it
            }
            // The chosen road carries the charger found for it; the others are distances only,
            // because no allowance is spent on a road the driver has not picked.
            val consequence = if (at == index && plan is ChargeStopPlan.Plan.Stop) {
                stopLine(plan, charger)
            } else {
                otherRoadLine(road.chain)
            }
            val charging = road.time?.takeIf { timed && it.stops > 0 }?.let {
                "\n  " + getString(
                    R.string.route_choices_with_charging,
                    format(it.minutes, "%.0f"),
                    format(it.chargeMinutes, "%.0f"),
                )
            }.orEmpty()
            val row = "$head$charging\n  $consequence" + (road.versus?.let { "\n  " + versusLine(it) } ?: "")
            lines += if (at == index) getString(R.string.route_choices_chosen, row) else row
            // The speed that removes the stop is about the road it was worked out on, so it sits
            // under that road and nowhere else.
            if (at == index && plan is ChargeStopPlan.Plan.Stop) {
                val headline = (whatIf as? RouteWhatIf.Result.Ready)?.headline
                lines += if (headline != null) {
                    getString(
                        R.string.route_choices_slower,
                        headline.speedKmh,
                        format(road.route.distanceKm, "%.0f"),
                        format(headline.delayMinutes, "%.0f"),
                    ) + "\n  " + getString(R.string.route_choices_removes_stop)
                } else {
                    getString(R.string.route_choices_slower_absent)
                }
            }
        }
        if (found.list.none { it.kind == Road.Kind.MOTORWAY_FREE } &&
            found.list.first().chain.legs.firstOrNull()?.plan is ChargeStopPlan.Plan.Stop
        ) {
            lines += getString(R.string.route_choices_no_motorway_absent)
        }
        when (found.tollFree) {
            TollFree.NO_ANSWER -> lines += getString(R.string.route_choices_second_not_offered)
            TollFree.SAME_ROAD -> lines += getString(R.string.route_choices_no_toll)
            TollFree.NOT_ASKED, TollFree.LISTED -> Unit
        }
        lines += getString(R.string.route_choices_estimated)
        lines += getString(R.string.route_choices_requests, found.requests)
        // Legs multiply requests, so the multiplication is on the card rather than in a log.
        if (chargerSearches > 0) {
            lines += getString(R.string.charge_stop_chain_searches, chargerSearches * 2)
        }
        binding.routeChoices.visibility = View.VISIBLE
        binding.routeChoices.text = headlined(lines.joinToString("\n"))
        renderRoadActions(found, index)
    }

    /**
     * One button per road, the chosen one included and labelled as such: the selection is read
     * from the words, never from a colour (DESIGN.md).
     */
    private fun renderRoadActions(found: Roads, index: Int) {
        val bar = binding.roadChoiceActions
        bar.removeAllViews()
        if (found.list.size < 2) {
            bar.visibility = View.GONE
            return
        }
        found.list.forEachIndexed { at, road ->
            val button = layoutInflater.inflate(R.layout.item_road_choice, bar, false) as MaterialButton
            val name = roadName(road)
            button.text = if (at == index) getString(R.string.route_choices_action_chosen, name)
            else getString(R.string.route_choices_action, name)
            button.isClickable = at != index
            button.setOnClickListener { choose(at) }
            bar.addView(button)
        }
        bar.visibility = View.VISIBLE
        render()
    }

    private fun roadName(road: Road): String = when (road.kind) {
        Road.Kind.PLANNED -> getString(R.string.route_choices_name_planned)
        Road.Kind.SECOND -> road.route.viaLabel?.let { getString(R.string.route_choices_name_via, it) }
            ?: getString(R.string.route_choices_name_second)
        Road.Kind.TOLL_FREE -> getString(R.string.route_choices_name_no_toll)
        Road.Kind.MOTORWAY_FREE -> getString(R.string.route_choices_name_no_motorway)
    }

    /** A road's own line: its name, its length, its time, and the time against the fastest. */
    private fun roadHead(road: Road, deltaMinutes: Double): String = getString(
        R.string.route_choices_road,
        roadName(road),
        format(road.route.distanceKm, "%.0f"),
        format(road.route.durationMinutes, "%.0f"),
        if (deltaMinutes < 0.5) getString(R.string.route_choices_delta_fastest)
        else getString(R.string.route_choices_delta_slower, format(deltaMinutes, "%.0f")),
    )

    /** Against the routed road, both figures and the band on the charge (CP-057 rule 2). */
    private fun versusLine(versus: RouteWhatIf.Alternative): String = getString(
        R.string.route_choices_versus,
        format(versus.distanceDeltaKm, "%+.0f"),
        format(-versus.savedPercentHigh, "%+.1f"),
        format(-versus.savedPercentLow, "%+.1f"),
    )

    /**
     * The planned row's own consequence: where the stop falls, and the charge left on reaching it.
     *
     * The charge *after* charging is deliberately absent. It depends on how long the driver
     * plugs in, which this app does not model and must not appear to.
     */
    private fun stopLine(plan: ChargeStopPlan.Plan.Stop, charger: Found?): String {
        val arrival = charger?.arrivalPercent
        return if (arrival == null) {
            getString(R.string.route_choices_stop_unknown, format(plan.afterKm, "%.0f"))
        } else {
            getString(
                R.string.route_choices_stop,
                format(charger.alongKm, "%.0f"),
                format(arrival, "%.0f"),
            )
        }
    }

    /**
     * The other road's consequence in one line: how many stops it needs, or why it has no answer.
     *
     * No charger is searched for it — CP-057 spends no allowance on a row the driver has not
     * chosen — so a stop here is a distance and nothing more.
     */
    private fun otherRoadLine(chain: ChargeStopPlan.Chain): String {
        chain.refusal?.let { return getString(R.string.route_choices_refused, refused(it)) }
        val stops = chain.stops
        return when (stops.size) {
            0 -> getString(
                R.string.route_choices_no_stop,
                format(chain.arrival?.arrivalPercent ?: 0.0, "%.0f"),
            )
            1 -> getString(
                R.string.route_choices_stop_unknown,
                format(stops.first().endKm, "%.0f"),
            )
            else -> getString(R.string.charge_stop_chain_stops, stops.size)
        }
    }

    private fun refused(reason: ChargeStopPlan.Reason): String = getString(
        when (reason) {
            ChargeStopPlan.Reason.NO_CHARGE -> R.string.charge_stop_refused_charge
            ChargeStopPlan.Reason.NO_ROUTE -> R.string.charge_stop_refused_route
            ChargeStopPlan.Reason.NO_RATE -> R.string.charge_stop_refused_rate
            ChargeStopPlan.Reason.BAND_TOO_WIDE -> R.string.charge_stop_refused_band
            ChargeStopPlan.Reason.NO_PROGRESS -> R.string.charge_stop_refused_progress
            ChargeStopPlan.Reason.TOO_MANY_LEGS -> R.string.charge_stop_refused_legs
        }
    )

    /**
     * The hand-off a route that never came back still owes the driver.
     *
     * Without a route this screen hid the navigate bar, which left exactly one enabled control on
     * it: the chooser, whose label is the place that was just chosen. A driver reads a button
     * carrying their destination as the way to go there, taps it, and the chooser reopens — the
     * loop reported from the car on 2026-09-10, and the same misread the pinned bar was built for
     * on 2026-09-09. Hiding the only way out of a screen is what made a failed route look like a
     * broken application.
     *
     * It also took back what the fallback of 2026-09-05 promised. A destination that cannot be
     * planned is still a destination the map can open at, and the map opening is worth more to
     * someone parked than an explanation of why the routing service said no.
     *
     * The destination is all there is to send: no route means no stop to pin and no leg to
     * follow, so [followed] is cleared rather than left holding a plan for an earlier trip, and
     * the note says the car is on its own instead of the button implying a plan behind it.
     */
    private fun renderUnplannedHandoff(
        place: OrsGeocode.Place,
        noteRes: Int = R.string.charge_stop_navigate_unplanned,
    ) {
        handoff = ChargeStopHandoff.unplanned(place)
        followed = null
        binding.navigateNote.visibility = View.VISIBLE
        binding.navigateNote.setText(noteRes)
    }

    /**
     * Offers to hand the plan to the car's navigation, and says what that hand-off cannot do.
     *
     * **The charging stop wins over the destination when there is one.** `geo:` carries a single
     * point, so a route planned *through* somewhere cannot be pinned by sending its endpoint —
     * the car would pick its own road and every figure on this screen would quietly become a
     * figure about a different trip. Sending the stop pins the leg the forecast is actually
     * about, and the driver sets the rest after charging. A stop with no charger found has no
     * coordinates, so that case falls back to the destination and says so.
     *
     * The caveat is a separate line, never the button's label. A button is read as a promise and
     * this one cannot make it: nothing here can stop the car choosing another road.
     */
    private fun renderHandoff(
        place: OrsGeocode.Place,
        plan: ChargeStopPlan.Plan,
        chargers: List<Found?>,
        route: OrsDirections.Route,
        price: RoadPrice?,
    ) {
        // The adapter takes the plan as it was planned: the destination, and every stop on the
        // way to it (CP-062 rule 8). Which of them the single-point channels get is
        // [ChargeStopHandoff]'s decision, tested there.
        val stops = if (plan is ChargeStopPlan.Plan.Stop) chargers.filterNotNull() else emptyList()
        followed = follow(place, plan, chargers.firstOrNull(), route, price)
        // Shape points only for a plan the companions can follow: the car then counts to the next
        // of them, and the leg's arithmetic on the followed plan is what stands in for its figure.
        // And only when the driver has not switched them off in the settings.
        val shapeAllowed = followed != null && ChargeStopHandoff.shapePointsEnabled(this)
        val target = ChargeStopHandoff.of(place, stops, route.takeIf { shapeAllowed })
        handoff = target
        binding.navigateNote.visibility = View.VISIBLE
        binding.navigateNote.setText(
            if (target.toStop) R.string.charge_stop_navigate_stop
            else R.string.charge_stop_navigate_destination
        )
        render()
    }

    /**
     * CP-058's frozen plan: the leg about to be driven, and nothing that identifies it.
     *
     * **The leg, not the route.** Where a charging stop was found the leg ends at the charger,
     * because arriving under the reserve at a destination the plan says to charge before is the
     * plan working, not the plan failing. A `Stop` with no charger found produces nothing at all:
     * that plan already says the trip does not work, and watching it drift adds nothing.
     *
     * The rate carries the climb, folded by the planner's own [ChargeStopPlan.effectiveRate], so
     * the comparison on the road is against the rate that actually planned rather than a second
     * arithmetic that would slowly disagree with it.
     *
     * The odometer is the adapter's, because `PERF_ODOMETER` answers nothing on this car
     * (CP-003). Without it there is no distance to measure a drive against, and the companion
     * says so rather than guessing from a trip that may not have been started.
     */
    private fun follow(
        place: OrsGeocode.Place,
        plan: ChargeStopPlan.Plan,
        charger: Found?,
        route: OrsDirections.Route,
        price: RoadPrice?,
    ): FollowedPlan.Values? {
        val soc = currentSoc() ?: return null
        val base = price?.rate ?: return null
        val legKm = when (plan) {
            is ChargeStopPlan.Plan.NoStop -> route.distanceKm
            is ChargeStopPlan.Plan.Stop -> charger?.alongKm ?: return null
            is ChargeStopPlan.Plan.Refused -> return null
        }
        if (!legKm.isFinite() || legKm <= 0.0) return null
        val effective = ChargeStopPlan.effectiveRate(base, route.distanceKm, price.grade)
        SaicNav.connect(this)
        val odometer = runCatching { SaicNav.totalMileageKm() }.getOrNull()?.toDouble()
            ?: snapshot?.odometerKm?.toDouble()
            ?: return null
        val settings = settingsFor(place)
        return FollowedPlan.Values(
            committedAtMs = System.currentTimeMillis(),
            odometerAtDepartureKm = odometer,
            drift = PlanDrift.Followed(
                legKm = legKm,
                socAtDeparturePercent = soc,
                plannedRatePercentPerKm = effective.percentPerKm,
                plannedUncertaintyPercentPerKm = effective.uncertaintyPercentPerKm,
                reservePercent = if (plan is ChargeStopPlan.Plan.Stop) settings.stopReservePercent
                else settings.reservePercent,
            ),
            sections = route.sections,
            toStop = charger != null && plan is ChargeStopPlan.Plan.Stop,
            curve = price.curve?.upTo(legKm),
            curveMeasured = price.drives > 0,
        )
    }

    /**
     * Sends it. The first thing this application asks a vehicle system to do rather than tell it.
     *
     * On a tap, once, moving or not (owner decision, 2026-11-09): handing a planned trip to the
     * car's own map is not a vehicle write, and a driver who planned while parked must still be
     * able to start it once rolling. Planning itself — destination, road choice — stays parked.
     */
    private fun navigate() {
        val target = handoff ?: return
        val uri = NavigationHandoff.geoUri(target.latitude, target.longitude, target.label)
            ?: run {
                announce(getString(R.string.charge_stop_navigate_bad_place))
                return
            }
        // No coordinates in the probe line: this file leaves the car on a USB stick. The map
        // package is a package name, which identifies the car's software and not the driver.
        ValidationProbe.record(ValidationQuestion.NAVIGATION_HANDOFF) {
            "driver tapped the handoff, to=${if (target.toStop) "charging stop" else "destination"}" +
                ", map=${MapApps.installedPackage(this) ?: "none installed"}"
        }
        // The map opens and the destination stays behind, on two drives now. The intent filters
        // say nothing because there are none; the exported activities are what is left to aim at,
        // so the next bundle carries their names instead of another round of guessing.
        ValidationProbe.record(ValidationQuestion.NAVIGATION_HANDOFF) {
            val entries = MapApps.entryPoints(this)
            if (entries.isEmpty()) "the map exports no activity this app is allowed to see"
            else "map entry points (${entries.size}): ${entries.joinToString(" | ")}"
        }
        // Written down on the tap and not on the render: this is the one unambiguous "I am
        // driving this" the app ever gets, and a plan merely looked at is not one being driven.
        // Recorded whether or not anything accepted the intent — the driver still chose it.
        followed?.let {
            FollowedPlan.write(
                this,
                it.copy(committedAtMs = System.currentTimeMillis(), shaped = target.shapePoints > 0),
            )
        }
            ?: FollowedPlan.clear(this)
        // Q10 otherwise says nothing until fifteen kilometres have been driven, and a drive cut
        // short then leaves it blank — indistinguishable from a companion that never armed.
        ValidationProbe.record(ValidationQuestion.PLAN_DRIFT) {
            followed?.let {
                "armed by the tap: leg=${String.format(Locale.ROOT, "%.0f", it.drift.legKm)} km, " +
                    "rate=${String.format(Locale.ROOT, "%.3f", it.drift.plannedRatePercentPerKm)} %/km, " +
                    "odometer=known, sections=${it.sections.size}"
            } ?: "not armed: no rate, no odometer, or a stop with no charger found"
        }
        announce(getString(R.string.charge_stop_navigate_sending))
        // Whatever the previous tap left running stops being the plan the moment this one starts.
        NavLegs.disarm()
        // Read here, on the main thread: the worker below must not race a road being chosen.
        val split = splitRoads(target)
        MapApps.androidAutoMap(this)?.let { return sendToAndroidAuto(target, it, split, uri) }
        sendToCar(target, split, uri)
    }

    /** The car's own navigation through the adapter, with the platform's `geo:` as the last rung. */
    private fun sendToCar(target: Handoff, split: Intent, uri: String) {
        // Off the main thread, and not as a nicety: the adapter's transaction is not `oneway`
        // and it fans out to every registered listener while holding the lock on its callback
        // list, so this call waits for the navigation app to come back.
        worker.execute {
            // A route already running would read true whatever this tap does, so it is read
            // first: after that, `isMapNavigating` can no longer prove anything about us.
            val wasGuiding = SaicNavGuidance.isMapNavigating() == true
            // The route handoff first, since the drive of 2026-09-09 16:34 settled which channel
            // drives: `route taken=true guiding=true`, against `goTo taken=true guiding=false` on
            // the same tap and on the tap before it. Telenav takes transaction 23 and does nothing
            // with it. `goTo` stays below as the rung for a head unit that behaves otherwise,
            // and [ChargeStopHandoff.sendsGoTo] says when it is reached.
            val route = target.destination?.let {
                runCatching { SaicNavGuidance.startNavFromEvRoute(it, target.pathway) }
                    .getOrDefault(false)
            } ?: false
            // Raised before the wait, not after it: the adapter drives guidance on the binder
            // and leaves the screen on this app, so the destination went over and the driver
            // watched a page that says *Transmission…*. The map comes up now and the polling
            // below only settles what the message will say.
            if (route) showMap(split)
            val routeGuided = route && !wasGuiding && carStartedGuiding()
            val sendsGoTo = ChargeStopHandoff.sendsGoTo(route, wasGuiding, routeGuided)
            val goTo = if (!sendsGoTo) false else target.point?.let {
                runCatching { SaicNavGuidance.goTo(it) }.getOrDefault(false)
            } ?: false
            if (goTo && !route) showMap(split)
            val guided = goTo && !wasGuiding && carStartedGuiding()
            // Every rung in one line, so a drive that ends with nothing happening still says
            // which rung refused rather than leaving the next build to guess again.
            ValidationProbe.record(ValidationQuestion.NAVIGATION_HANDOFF) {
                "channels: adapter=${SaicNavGuidance.isAvailable}, guiding before=$wasGuiding, " +
                    "goTo taken=$goTo guiding=$guided, route taken=$route guiding=$routeGuided"
            }
            // A plan with a charging stop is two legs, and the chain hands the second one over
            // when the first is done. Armed behind whichever channel the adapter took, `goTo` or
            // the route: the route carries a pathway, but nothing on this car has yet shown that
            // Telenav drives through it, and the chain is harmless if it does — guidance simply
            // stays on to the end and the chain finishes without sending anything.
            if (route || goTo) NavLegs.arm(target.legs) else NavLegs.disarm()
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                when {
                    guided || routeGuided -> {
                        guidanceRunning(target, viaRoute = routeGuided)
                        returnToDashboard()
                    }
                    // Accepted, and the car cannot say what came of it because it was already
                    // guiding when the tap happened. Reported as asked, never as started.
                    wasGuiding && (route || goTo) -> guidanceAsked(target, viaGoTo = goTo)
                    route -> sentAsRoute(target)
                    else -> sendAsPoint(target, uri)
                }
            }
        }
    }

    /**
     * CP-094: the map full screen, and the companion over its right quarter where this head unit
     * lets [MapCompanionOverlay] draw. If it cannot, the map simply stays full screen.
     */
    private fun showMap(split: Intent) {
        MapApps.toForeground(this)
        if (MapCompanionOverlay.possible(this)) MapCompanionOverlay.show(this, split)
    }

    /**
     * The split screen, carrying the roads this plan offered so the driver still sees the trade
     * once the map is up. The charge band is against the routed road, so the routed road has none.
     * With a stop or a shape point, the car's remaining distance is to that waypoint, so the
     * road's length goes too, and where the stop sits along it.
     */
    private fun splitRoads(target: Handoff): Intent {
        val found = roads
        val list = found?.list.orEmpty().map { road ->
            SplitCompanion.SplitRoad(
                roadName(road),
                road.route.distanceKm,
                road.route.durationMinutes,
                road.versus?.let { -it.savedPercentHigh },
                road.versus?.let { -it.savedPercentLow },
            )
        }
        val routeKm = found?.list?.getOrNull(chosen)?.route?.distanceKm
        return SplitCompanion.intent(
            list, chosen, target.toStop, routeKm,
            shaped = target.shapePoints > 0, stopKm = target.firstStopKm,
            home = found?.let { DestinationFavorites.isHome(this, it.place) } == true,
        )
    }

    /**
     * The plan is being driven, so this screen is over: back to the dashboard.
     *
     * **On the driver's return, never now.** The map is in front by now and it is what the driver
     * is about to follow; starting the dashboard here would pull this app over it, and so does
     * finishing: on 2026-10-25 (build 157) a `finish()` a second after the map came up put
     * ArrivalForecastActivity back over it, untouched, and took the companion with it. So the
     * screen only goes in [onRestart], when the driver has brought this app back themselves,
     * and the dashboard — with the drift companion on it — is what they land on.
     *
     * Only on the one outcome the car confirmed. A handoff that was merely accepted, or refused,
     * leaves the screen where it is, because the sentence saying so is the only place the driver
     * can read what happened.
     */
    private fun returnToDashboard() {
        finishOnReturn = true
    }

    /**
     * Waits for the navigation app to say it is guiding, and gives up saying nothing happened.
     *
     * The flag comes back through `MapService` from the navigation app itself, so this is the map
     * answering rather than this app hoping. The wait exists because a destination has to be
     * routed before guidance begins, and that takes seconds on a head unit; it runs on the worker
     * and the screen stays on *Transmission…* meanwhile.
     */
    private fun carStartedGuiding(): Boolean {
        repeat(GUIDANCE_POLLS) {
            Thread.sleep(GUIDANCE_POLL_MS)
            if (SaicNavGuidance.isMapNavigating() == true) return true
        }
        return false
    }

    /** The map says it is guiding, and it was not before the tap. The one unambiguous outcome. */
    private fun guidanceRunning(target: Handoff, viaRoute: Boolean) {
        ValidationProbe.record(ValidationQuestion.NAVIGATION_HANDOFF) {
            "the car is guiding: channel=${if (viaRoute) "startNavFromEVRout" else "goTo"}" +
                ", to=${if (target.toStop) "charging stop" else "destination"}" +
                ", pathway=${target.pathway.size} point(s)" +
                ", confirmed by isMapNavigating"
        }
        announce(
            getString(
                if (target.toStop) R.string.charge_stop_navigate_guiding_on_stop
                else R.string.charge_stop_navigate_guiding_on
            )
        )
    }

    /**
     * The adapter took the command while a route was already running, which is the one case the
     * car cannot answer: `isMapNavigating` was true before the tap and stays true after it,
     * whatever the navigation app did with the new destination. Said as asked, never as started.
     */
    private fun guidanceAsked(target: Handoff, viaGoTo: Boolean) {
        ValidationProbe.record(ValidationQuestion.NAVIGATION_HANDOFF) {
            "adapter took ${if (viaGoTo) "goTo" else "startNavFromEVRout"}: " +
                "to=${if (target.toStop) "charging stop" else "destination"}; " +
                "already guiding before the tap, so the car cannot say what came of it"
        }
        announce(
            getString(
                if (target.toStop) R.string.charge_stop_navigate_guiding_stop
                else R.string.charge_stop_navigate_guiding
            )
        )
    }

    /**
     * The route went over and the car is not guiding. That is what the drive of 2026-09-09 saw:
     * MG4 Navigator showed the destination and stayed put, and the flag now says as much instead
     * of leaving it to the driver to notice. The map has the route; starting it is a tap on the
     * map, and the screen says so rather than pretending the trip is under way.
     */
    private fun sentAsRoute(target: Handoff) {
        ValidationProbe.record(ValidationQuestion.NAVIGATION_HANDOFF) {
            "adapter took the route: pathway=${target.pathway.size} point(s), destination=1; " +
                "goTo did not start guidance and neither did this — isMapNavigating stayed false"
        }
        announce(
            getString(
                // The pathway may hold shape points alone; the sentence names a stop only if there is one.
                if (!target.toStop) R.string.charge_stop_navigate_route
                else R.string.charge_stop_navigate_route_via
            )
        )
    }

    /**
     * The driver chose Android Auto for the split. Nothing goes to the car's adapter: MG4
     * Navigator would guide in the background, a second voice under Google Maps. Android Auto
     * takes no destination from the head unit either, so the place is shown to be dictated.
     */
    private fun sendToAndroidAuto(target: Handoff, mg4Link: Intent, split: Intent, uri: String) {
        val opened = runCatching { startActivity(mg4Link) }.isSuccess
        if (opened && MapCompanionOverlay.possible(this)) MapCompanionOverlay.show(this, split, untilClosed = true)
        val place = target.label?.takeIf { it.isNotBlank() }
            ?: String.format(Locale.ROOT, "%.5f, %.5f", target.latitude, target.longitude)
        if (!opened) return announce(getString(R.string.charge_stop_navigate_none))
        announce(getString(R.string.charge_stop_navigate_android_auto, place))
        val app = applicationContext
        val credentials = RoutingCredentials.read(this)
        worker.execute {
            // The address at the point, for the assistant to hear: the route already sent this
            // point to the same service, so asking for its address tells it nothing new.
            // A numbered address first; the nearest anything only when there is none around.
            val address = credentials?.let { key ->
                fun reverse(housesOnly: Boolean) = (geocode.get(
                    key, OrsGeocode.REVERSE_PATH,
                    OrsGeocode.reverseQuery(target.latitude, target.longitude, housesOnly),
                ) as? RoutingTransport.Result.Ok)?.let { ok -> OrsGeocode.spokenAddress(ok.body) }
                reverse(housesOnly = true) ?: reverse(housesOnly = false)
            }
            runOnUiThread {
                var spoken = false
                val handoff = ++assistantHandoffs
                // MG4Link#78: a phone still connecting gets the command once its session is up.
                val now = Mg4LinkSession.whenConnected(System.currentTimeMillis()) {
                    spoken = Mg4LinkAssistant.navigate(app, target.latitude, target.longitude, address)
                    if (spoken) confirmPhoneGuidance(handoff, target, split, uri, address, System.currentTimeMillis(), retried = false)
                }
                ValidationProbe.record(ValidationQuestion.NAVIGATION_HANDOFF) {
                    "android auto split: MG4Link opened, assistant command " +
                        "${if (!now) "waiting for the session" else "sent=$spoken"} " +
                        "(${if (address == null) "coordinates" else "address"}), nothing sent to the adapter"
                }
                if (spoken && !isFinishing && !isDestroyed) {
                    announce(getString(R.string.charge_stop_navigate_android_auto_spoken, address ?: place))
                }
            }
        }
    }

    /**
     * The assistant command is a sentence spoken to the phone: it fails without internet on the
     * phone, when the head unit's voice is not ready, or when the assistant mishears it
     * (2026-12-11). Only the phone's guidance proves it worked, so with none after
     * [PHONE_GUIDANCE_WAIT_MS] the command goes once more, and with none after that the car's own
     * navigation takes the route: offline, and the only way left to start guidance.
     */
    private fun confirmPhoneGuidance(
        handoff: Int, target: Handoff, split: Intent, uri: String, address: String?, sentAtMs: Long, retried: Boolean,
    ) {
        confirmHandler.postDelayed({
            // A newer tap owns the handoff; a closed screen has no worker left for the adapter.
            if (handoff != assistantHandoffs || isFinishing || isDestroyed) return@postDelayed
            val guided = Mg4LinkGuidance.guidedSince(sentAtMs)
            ValidationProbe.record(ValidationQuestion.NAVIGATION_HANDOFF) {
                "android auto split: phone guiding=$guided ${PHONE_GUIDANCE_WAIT_MS / 1000} s after the " +
                    "${if (retried) "second" else "first"} assistant command"
            }
            when {
                guided -> Unit
                !retried -> Mg4LinkSession.whenConnected(System.currentTimeMillis()) {
                    if (Mg4LinkAssistant.navigate(applicationContext, target.latitude, target.longitude, address)) {
                        confirmPhoneGuidance(handoff, target, split, uri, address, System.currentTimeMillis(), retried = true)
                    } else {
                        sendToCar(target, split, uri)
                    }
                }
                else -> {
                    announce(getString(R.string.charge_stop_navigate_android_auto_failed))
                    sendToCar(target, split, uri)
                }
            }
        }, PHONE_GUIDANCE_WAIT_MS)
    }

    /** The adapter refused or is not there: the platform's own channel, one point, as before. */
    private fun sendAsPoint(target: Handoff, uri: String) {
        val outcome = MapApps.open(this, uri, target.latitude, target.longitude)
        ValidationProbe.record(ValidationQuestion.NAVIGATION_HANDOFF) {
            when (outcome) {
                MapApps.Outcome.SENT -> "accepted by something, with the destination"
                MapApps.Outcome.MAP_ONLY ->
                    "map opened by component; whether it read the destination is what the " +
                        "driver has to say, because nothing on this car reports it back"
                MapApps.Outcome.NONE -> "nothing accepted geo: and no map component is installed"
            }
        }
        announce(
            when (outcome) {
                MapApps.Outcome.SENT -> getString(R.string.charge_stop_navigate_sent)
                // The place the driver now has to type, in the one notation a search field
                // takes: a French head unit would render 43,5 and the comma is the separator.
                MapApps.Outcome.MAP_ONLY -> getString(
                    R.string.charge_stop_navigate_map_only,
                    String.format(Locale.ROOT, "%.5f, %.5f", target.latitude, target.longitude),
                )
                MapApps.Outcome.NONE -> getString(R.string.charge_stop_navigate_none)
            }
        )
    }

    private fun renderCharger(plan: ChargeStopPlan.Plan, chargers: List<Found?>) {
        val charger = chargers.firstOrNull()
        if (plan !is ChargeStopPlan.Plan.Stop) {
            binding.chargerPlace.visibility = View.GONE
            binding.chargerSource.visibility = View.GONE
            return
        }
        binding.chargerPlace.visibility = View.VISIBLE
        if (charger == null) {
            binding.chargerSource.visibility = View.GONE
            binding.chargerPlace.text = if (RoutingCredentials.isChargerConfigured(this)) {
                getString(R.string.charge_stop_charger_none)
            } else {
                getString(R.string.charge_stop_charger_absent)
            }
            return
        }
        val place = chargerLine(charger)
        val arrival = charger.arrivalPercent
            ?.let { getString(R.string.charge_stop_charger_arrival, format(it, "%.0f")) }
        val working = if (charger.charger.operational == false) {
            getString(R.string.charge_stop_charger_not_operational)
        } else {
            null
        }
        binding.chargerPlace.text = listOfNotNull(place, arrival, working, fallbackLine(charger)).joinToString("\n")

        // Open Charge Map's terms require the data provider's own attribution, visible to the
        // driver: half the dataset is imported and is not OCM's to license. Every leg's charger
        // is on the screen, so every leg's provider is named.
        val provider = chargers.filterNotNull()
            .flatMap { listOfNotNull(it, it.fallback) }
            .mapNotNull { it.charger.operator ?: it.charger.dataProvider }
            .distinct()
            .joinToString(", ")
            .ifEmpty { getString(R.string.value_unavailable) }
        binding.chargerSource.visibility = View.VISIBLE
        binding.chargerSource.text = charger.charger.verifiedAt?.let {
            getString(R.string.charge_stop_charger_source, provider, it.take(10))
        } ?: getString(R.string.charge_stop_charger_source_undated, provider)
    }

    private fun announce(text: String) {
        message = text
        render()
    }

    private fun render() {
        binding.root.removeCallbacks(gateExpiry)
        val nowMs = System.currentTimeMillis()
        val gate = ParkedDeletionPolicy.gate(speedKmh, speedObservedAtMs, nowMs)
        if (gate == ParkedDeletionGate.PARKED) {
            val ageMs = nowMs - checkNotNull(speedObservedAtMs)
            binding.root.postDelayed(
                gateExpiry,
                ParkedDeletionPolicy.MAX_READING_AGE_MS - ageMs + 1L,
            )
        }
        val usable = gate == ParkedDeletionGate.PARKED
        binding.chooseDestinationAction.isEnabled = usable
        // Disabled, never hidden: the action stays where the driver last saw it, and a button
        // that is on screen and grey says "not yet" where an absent one says "this screen has
        // no way out of it".
        // Not behind the parked gate: see [navigate].
        binding.navigateAction.isEnabled = handoff != null
        for (at in 0 until binding.roadChoiceActions.childCount) {
            binding.roadChoiceActions.getChildAt(at).isEnabled = usable
        }

        binding.chargeStopStatus.text = message ?: when (gate) {
            ParkedDeletionGate.MOVING -> getString(R.string.charge_stop_moving)
            ParkedDeletionGate.SPEED_UNAVAILABLE ->
                getString(R.string.charge_stop_speed_unavailable)
            ParkedDeletionGate.PARKED ->
                if (RoutingCredentials.isConfigured(this)) getString(R.string.charge_stop_idle)
                else getString(R.string.charge_stop_not_configured)
        }
        message = null
    }

    /** Probe text is read at a desk, not by a driver: point decimals, whatever the locale. */
    private fun probeFormat(value: Double, pattern: String): String =
        String.format(Locale.ROOT, pattern, value)

    private fun format(value: Double, pattern: String): String =
        String.format(Locale.getDefault(), pattern, value)

    /** A charger, where it falls on this route, and the charge left on reaching it. */
    /**
     * CP-057: a road this trip can be driven on, chained, and compared with the routed one.
     *
     * [versus] is null on the routed road itself, and wherever there is no rate to cost a road.
     */
    private data class Road(
        val kind: Kind,
        val route: OrsDirections.Route,
        val chain: ChargeStopPlan.Chain,
        val versus: RouteWhatIf.Alternative?,
        /** Null when the plan stops short of the destination. */
        val time: RoadTime?,
    ) {
        enum class Kind { PLANNED, SECOND, TOLL_FREE, MOTORWAY_FREE }
    }

    /** What came of asking for a road without tolls, on a trip ORS offers no second road for. */
    private enum class TollFree { NOT_ASKED, NO_ANSWER, SAME_ROAD, LISTED }

    /** The forecast every road of one plan is priced with, and the departure it is read from. */
    private class Air(val weather: RouteWeather?, val departMs: Long, val asked: Boolean)

    /** Every road one planning action brought back, the routed one first. */
    private data class Roads(
        val place: OrsGeocode.Place,
        val list: List<Road>,
        val requests: Int,
        val tollFree: TollFree,
        val air: Air,
    )

    internal companion object {
        /** The split screen's destination button: this screen opens on its chooser. */
        const val EXTRA_CHOOSE_DESTINATION = "charge_stop.choose_destination"

        /** Exported through the NavigateRequest alias; EVTasker's Navigate action sends it. */
        const val ACTION_NAVIGATE = "com.evsuite.chargepilot.action.NAVIGATE"

        /** "lat,lon" or an address. */
        const val EXTRA_DESTINATION = "destination"
        private const val EXTRA_PREVIEW_SOC = "preview.soc"
        private const val EXTRA_PREVIEW_RANGE = "preview.range"
        const val HISTORY_FILE = "trips.json"

        /**
         * How many routes to ask ORS for. One request either way, so the second road costs the
         * driver's quota nothing until the driver picks it.
         */
        const val ALTERNATIVES = 2

        /**
         * The road that spends the least charge, or null when the bands overlap and the estimate
         * cannot tell the roads apart. Each range is the charge a road saves against the routed
         * one, low to high; the routed road's is zero. A road wins only if its worst case beats
         * every other road's best case.
         */
        internal fun thriftiest(saved: List<ClosedFloatingPointRange<Double>>): Int? =
            if (saved.size < 2) null else saved.indices.singleOrNull { at ->
                saved.indices.all { other -> other == at || saved[at].start > saved[other].endInclusive }
            }

        /** ORS refuses alternatives past this distance, and the whole request with them (2004). */
        const val ALTERNATIVES_MAX_KM = 100.0

        /** Enough sections for a validation line to show the shape of a route, not all of it. */
        const val VALIDATION_SECTIONS = 8

        /**
         * How long to let the navigation app route a destination before calling a channel dead.
         *
         * Four seconds was measured against a road the head unit already had offline, and the
         * bundle of 2026-09-10 caught it short: the route was taken at thirty-four seconds and
         * `isMapNavigating` only turned true at forty, so a channel that worked was recorded as
         * refused and the second one was tried on top of it. Eight covers the six that were
         * seen, and the wait is a worker thread — the screen is not blocked on it.
         */
        const val GUIDANCE_POLLS = 16
        const val GUIDANCE_POLL_MS = 500L

        /** How long the phone gets to start guiding after an assistant command: about 10 s on the car when it works. */
        const val PHONE_GUIDANCE_WAIT_MS = 25_000L
    }
}
