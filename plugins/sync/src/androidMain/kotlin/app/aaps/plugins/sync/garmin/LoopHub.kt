package app.aaps.plugins.sync.garmin

import app.aaps.core.data.model.GV
import app.aaps.core.data.model.GlucoseUnit
import app.aaps.core.data.model.RM
import app.aaps.core.data.model.TT
import app.aaps.core.interfaces.overview.InsulinNow
import app.aaps.core.interfaces.overview.SmbState
import app.aaps.core.interfaces.profile.Profile
import java.time.Instant

/** Abstraction from all the functionality we need from the AAPS app. */
interface LoopHub {

    /** Returns the active insulin profile. */
    val currentProfile: Profile?

    /** Returns the name of the active insulin profile. */
    val currentProfileName: String

    /** Returns the glucose unit (mg/dl or mmol/l) as selected by the user. */
    val glucoseUnit: GlucoseUnit

    /** Returns the remaining bolus insulin on board. */
    val insulinOnboard: Double

    /** Returns the basal insulin on board. */
    val insulinBasalOnboard: Double

    /** Returns the remaining carbs on board. */
    val carbsOnboard: Double?

    /** Returns true if the pump is connected. */
    val isConnected: Boolean

    /** Returns the running mode record in force now. It is the same record Wear shows, so the
     *  watch can tell closed loop from suspended, disconnected or disabled, which a plain
     *  "loop enabled" flag could not. */
    val runningMode: RM

    /** Returns true if the current profile is set of a limited amount of time. */
    val isTemporaryProfile: Boolean

    /** Returns the factor by which the basal rate is currently raised (> 1) or lowered (< 1). */
    val temporaryBasal: Double

    /** What the loop does with insulin now, as the overview shows it: direction, basal % and SMB. */
    val insulinNow: InsulinNow?

    /** SMB as the overview's triangle shows it: off, allowed or not allowed by the last loop run. */
    val smbState: SmbState?

    /** Returns the lower bound of the target glucose range. */
    val lowGlucoseMark: Double

    /** Returns the upper bound of the target glucose range. */
    val highGlucoseMark: Double

    /** Returns the currently active temporary target, if any. */
    val temporaryTarget: TT?

    /** Reservoir and cannula/pod age with AAPS' own status light thresholds,
     *  so the watch warns at the same points as the AAPS overview. */
    val pumpStatus: PumpStatus?

    /** Tells the loop algorithm that the pump is physically connected. */
    fun connectPump()

    /** Tells the loop algorithm that the pump will be physically disconnected
     *  for the given number of minutes. */
    fun disconnectPump(minutes: Int)

    /** Retrieves the glucose values starting at from. */
    fun getGlucoseValues(from: Instant, ascending: Boolean): List<GV>

    /** Notifies the system that carbs were eaten and stores the value. */
    fun postCarbs(carbohydrates: Int)

    /** Stores hear rate readings that a taken and averaged of the given interval. */
    fun storeHeartRate(
        samplingStart: Instant, samplingEnd: Instant,
        avgHeartRate: Int,
        device: String?
    )

    /** Stores the steps of the last minutes at [timestamp], one record per window.
     *
     * @param stepsPerWindow steps by window length in minutes (5, 10, 15, 30, 60, 180).
     *   Each window gets its own record with that length as duration and all given
     *   counts, the way the Wear OS app stores steps. The Automation "Steps count"
     *   trigger reads the record whose duration is the window it checks.
     */
    fun storeStepsCount(
        timestamp: Instant,
        stepsPerWindow: Map<Int, Int>,
        device: String?
    )
}

data class PumpStatus(
    /** Units (U100). Null when unknown, and for a patch pump at its max reading,
     *  which only means "at least this much" (Omnipod shows 50+). */
    val reservoir: Double?,
    /** 0 = ok, 1 = warning, 2 = critical. */
    val reservoirLevel: Int,
    /** Last cannula change; for patch pumps this is the pod/patch change. */
    val cannulaChange: Instant?,
    val cannulaWarnHours: Int,
    val cannulaCritHours: Int,
)
