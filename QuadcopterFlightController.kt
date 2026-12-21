package com.banumusateam.digitalpid

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

data class AxisTelemetry(
    val measuredAngle: Double = 0.0,
    val measuredRate: Double = 0.0,
    val angleError: Double = 0.0,
    val anglePIDOutput: Double = 0.0,
    val rateError: Double = 0.0,
    val torqueOutput: Double = 0.0
)

data class QuadcopterTelemetry(
    val pitch: AxisTelemetry = AxisTelemetry(),
    val roll: AxisTelemetry = AxisTelemetry(),
    val yaw: AxisTelemetry = AxisTelemetry()
)

class QuadcopterFlightController(context: Context) : SensorEventListener {

    companion object {
        // 400 milliseconds refresh period for phone display windows
        private const val UI_UPDATE_INTERVAL_MS = 400L

        // Fixed array index order for USB transmission: [Pitch, Roll, Yaw]
        const val INDEX_PITCH = 0
        const val INDEX_ROLL = 1
        const val INDEX_YAW = 2
    }

    val pitchController = CascadeAxisController("PITCH")
    val rollController = CascadeAxisController("ROLL")
    val yawController = CascadeAxisController("YAW")

    val usbController = UsbSerialController(context)

    // Sensor arrays: [0] = Roll, [1] = Pitch, [2] = Yaw
    @Volatile private var angles = DoubleArray(3)
    @Volatile private var rates = DoubleArray(3)

    // Final PID output Torque array sent via USB in order: [0] = Pitch, [1] = Roll, [2] = Yaw
    val finalTorqueArray = DoubleArray(3)

    // Thread-safe volatile mirror for web server streaming across Dispatchers.IO
    @Volatile private var appliedPitchTorque: Double = 0.0
    @Volatile private var appliedRollTorque: Double = 0.0
    @Volatile private var appliedYawTorque: Double = 0.0

    // Embedded Web Server streaming Angular Speeds (at server dt) and Final Output Torques (at each section's PID Ts)
    val rateServer = RateTelemetryServer(context) {
        TelemetryStreamSnapshot(
            pitchRate = rates[1],
            rollRate = rates[0],
            yawRate = rates[2],
            pitchTorque = appliedPitchTorque,
            rollTorque = appliedRollTorque,
            yawTorque = appliedYawTorque,
            pitchSampleTimeMs = pitchController.sampleTimeRateMs,
            rollSampleTimeMs = rollController.sampleTimeRateMs,
            yawSampleTimeMs = yawController.sampleTimeRateMs
        )
    }

    private val sensorManager = context.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
    private val rotationSensor = sensorManager?.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)
    private val gyroSensor = sensorManager?.getDefaultSensor(Sensor.TYPE_GYROSCOPE)

    private val controllerScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var controlLoopJob: Job? = null

    private val _telemetry = MutableStateFlow(QuadcopterTelemetry())
    val telemetry: StateFlow<QuadcopterTelemetry> = _telemetry

    fun startController() {
        registerSensors()
        if (controlLoopJob?.isActive == true) return

        controlLoopJob = controllerScope.launch {
            var lastPitchAngleTick = System.currentTimeMillis()
            var lastRollAngleTick = System.currentTimeMillis()
            var lastYawAngleTick = System.currentTimeMillis()

            var lastPitchRateTick = System.currentTimeMillis()
            var lastRollRateTick = System.currentTimeMillis()
            var lastYawRateTick = System.currentTimeMillis()

            var lastUiUpdateTick = 0L

            while (isActive) {
                val now = System.currentTimeMillis()

                // 1. Independent Inner Angle PID Loops
                if (now - lastPitchAngleTick >= pitchController.sampleTimeAngleMs) {
                    pitchController.stepAngle(angles[1])
                    lastPitchAngleTick = now
                }
                if (now - lastRollAngleTick >= rollController.sampleTimeAngleMs) {
                    rollController.stepAngle(angles[0])
                    lastRollAngleTick = now
                }
                if (now - lastYawAngleTick >= yawController.sampleTimeAngleMs) {
                    yawController.stepAngle(angles[2])
                    lastYawAngleTick = now
                }

                // 2. Independent Outer Rate -> Torque PID Loops
                var rateUpdated = false
                if (now - lastPitchRateTick >= pitchController.sampleTimeRateMs) {
                    pitchController.stepRate(rates[1])
                    lastPitchRateTick = now
                    rateUpdated = true
                }
                if (now - lastRollRateTick >= rollController.sampleTimeRateMs) {
                    rollController.stepRate(rates[0])
                    lastRollRateTick = now
                    rateUpdated = true
                }
                if (now - lastYawRateTick >= yawController.sampleTimeRateMs) {
                    yawController.stepRate(rates[2])
                    lastYawRateTick = now
                    rateUpdated = true
                }

                // Pack the 3 final Torque outputs into [Pitch, Roll, Yaw] for USB and Web Server
                if (rateUpdated) {
                    val pTorque = if (pitchController.enableRate) pitchController.ratePID.currentOutput else 0.0
                    val rTorque = if (rollController.enableRate) rollController.ratePID.currentOutput else 0.0
                    val yTorque = if (yawController.enableRate) yawController.ratePID.currentOutput else 0.0

                    appliedPitchTorque = pTorque
                    appliedRollTorque = rTorque
                    appliedYawTorque = yTorque

                    finalTorqueArray[INDEX_PITCH] = pTorque
                    finalTorqueArray[INDEX_ROLL] = rTorque
                    finalTorqueArray[INDEX_YAW] = yTorque

                    usbController.sendTorqueArray(finalTorqueArray)
                }

                // 3. Update UI Display Windows every 400 milliseconds
                if (now - lastUiUpdateTick >= UI_UPDATE_INTERVAL_MS) {
                    _telemetry.value = QuadcopterTelemetry(
                        pitch = buildTelemetry(pitchController, angles[1], rates[1]),
                        roll = buildTelemetry(rollController, angles[0], rates[0]),
                        yaw = buildTelemetry(yawController, angles[2], rates[2])
                    )
                    lastUiUpdateTick = now
                }

                delay(1L)
            }
        }
    }

    fun stopAll() {
        controlLoopJob?.cancel()
        pitchController.stopAngle(); pitchController.stopRate()
        rollController.stopAngle(); rollController.stopRate()
        yawController.stopAngle(); yawController.stopRate()

        appliedPitchTorque = 0.0
        appliedRollTorque = 0.0
        appliedYawTorque = 0.0

        finalTorqueArray[INDEX_PITCH] = 0.0
        finalTorqueArray[INDEX_ROLL] = 0.0
        finalTorqueArray[INDEX_YAW] = 0.0
        usbController.sendTorqueArray(finalTorqueArray)

        rateServer.cleanup()
        usbController.unregister()
        sensorManager?.unregisterListener(this)
    }

    private fun buildTelemetry(ctrl: CascadeAxisController, angle: Double, rate: Double): AxisTelemetry {
        val liveAngleError = if (ctrl.enableAngle) {
            ctrl.anglePID.currentError
        } else {
            ctrl.desiredAngle - angle
        }

        return AxisTelemetry(
            measuredAngle = angle,
            measuredRate = rate,
            angleError = liveAngleError,
            anglePIDOutput = ctrl.filteredAnglePIDOutput,
            rateError = ctrl.ratePID.currentError,
            torqueOutput = if (ctrl.enableRate) ctrl.ratePID.currentOutput else 0.0
        )
    }

    private fun registerSensors() {
        rotationSensor?.let { sensorManager?.registerListener(this, it, SensorManager.SENSOR_DELAY_FASTEST) }
        gyroSensor?.let { sensorManager?.registerListener(this, it, SensorManager.SENSOR_DELAY_FASTEST) }
    }

    override fun onSensorChanged(event: SensorEvent) {
        if (event.sensor.type == Sensor.TYPE_ROTATION_VECTOR) {
            val rotationMatrix = FloatArray(9)
            val orientation = FloatArray(3)
            SensorManager.getRotationMatrixFromVector(rotationMatrix, event.values)
            SensorManager.getOrientation(rotationMatrix, orientation)
            angles[0] = Math.toDegrees(orientation[2].toDouble()) // Roll
            angles[1] = Math.toDegrees(orientation[1].toDouble()) // Pitch
            angles[2] = Math.toDegrees(orientation[0].toDouble()) // Yaw
        } else if (event.sensor.type == Sensor.TYPE_GYROSCOPE) {
            rates[0] = Math.toDegrees(event.values[1].toDouble()) // Roll Rate (Y-axis gyro)
            rates[1] = Math.toDegrees(event.values[0].toDouble()) // Pitch Rate (X-axis gyro)
            rates[2] = Math.toDegrees(event.values[2].toDouble()) // Yaw Rate (Z-axis gyro)
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}
}
