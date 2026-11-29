package cl.inacap.monitoriot

internal sealed interface LightSample {
    data class Valid(val percent: Int) : LightSample {
        init {
            require(percent in 0..100)
        }
    }

    data object Missing : LightSample
    data object Invalid : LightSample
}

internal data class BlindState(
    val sample: LightSample,
    val threshold: Int,
    val automatic: Boolean,
    val open: Boolean,
) {
    val light: Int? get() = (sample as? LightSample.Valid)?.percent
    val belowThreshold: Boolean get() = light?.let { it < threshold } == true
    val sensorFault: Boolean get() = sample !is LightSample.Valid
}

internal sealed interface BlindCommand {
    data class Manual(val open: Boolean) : BlindCommand
    data object Automatic : BlindCommand
    data class Threshold(val percent: Int) : BlindCommand
}

internal fun BlindCommand.isReflectedIn(state: BlindState): Boolean = when (this) {
    is BlindCommand.Manual -> !state.sensorFault && !state.automatic && state.open == open
    BlindCommand.Automatic -> state.automatic
    is BlindCommand.Threshold -> state.threshold == percent
}

internal class BlindController(initialLight: Int = 50) {
    private var sample: LightSample = LightSample.Valid(initialLight)
    private var threshold = 50
    private var manualPosition: Boolean? = null

    fun updateSample(percent: Int?) {
        sample = when {
            percent == null -> LightSample.Missing
            percent in 0..100 -> LightSample.Valid(percent)
            else -> LightSample.Invalid
        }
        if (sample !is LightSample.Valid) manualPosition = null
    }

    fun snapshot() = BlindState(
        sample = sample,
        threshold = threshold,
        automatic = manualPosition == null,
        open = (sample as? LightSample.Valid)?.let { manualPosition ?: (it.percent < threshold) } ?: false,
    )

    fun apply(command: BlindCommand): BlindState? {
        when (command) {
            is BlindCommand.Manual -> {
                if (sample !is LightSample.Valid) return null
                manualPosition = command.open
            }
            BlindCommand.Automatic -> manualPosition = null
            is BlindCommand.Threshold -> {
                require(command.percent in 10..90)
                threshold = command.percent
            }
        }
        return snapshot()
    }

    fun linkLost() {
        manualPosition = null
    }
}
