package com.rtbishop.look4sat.core.domain.logbook

import com.rtbishop.look4sat.core.domain.model.NominalFrequencies
import com.rtbishop.look4sat.core.domain.utility.isFmVoiceMode

/** Do not mutate a signed, uploaded, confirmed or provider-owned QSO. */
private fun QsoRecord.canRecoverBands(): Boolean =
    status == QsoStatus.COMPLETE && !lotwUploaded && !lotwConfirmed && !lotwReceived &&
        !wavelogUploaded && !qslConfirmed && !eqslConfirmed && syncOrigin.isBlank() && wavelogStation.isBlank()

fun QsoRecord.needsFmPairRecovery(): Boolean =
    canRecoverBands() && satelliteName.isNotBlank() && mode.isFmVoiceMode() &&
        ((txFrequencyHz == null && band.isBlank()) || (rxFrequencyHz == null && rxBand.isBlank()))

/** Fill blanks only. A catalog pair is used only for fixed FM, never for a linear passband. */
fun QsoRecord.recoverMissingBands(pair: NominalFrequencies? = null): QsoRecord {
    if (!canRecoverBands()) return this
    val txBand = band.ifBlank { frequencyBand(txFrequencyHz) }
    val receiveBand = rxBand.ifBlank { frequencyBand(rxFrequencyHz) }
    val filled = copy(band = txBand, rxBand = receiveBand)
    if (!needsFmPairRecovery() || pair == null) return filled
    val up = pair.uplinkHz ?: return filled
    val down = pair.downlinkHz ?: return filled
    val upBand = frequencyBand(up)
    val downBand = frequencyBand(down)
    if (upBand.isBlank() || downBand.isBlank()) return filled
    if ((txFrequencyHz != null && !frequencyBand(txFrequencyHz).equals(upBand, true)) ||
        (rxFrequencyHz != null && !frequencyBand(rxFrequencyHz).equals(downBand, true)) ||
        (txBand.isNotBlank() && !txBand.equals(upBand, true)) ||
        (receiveBand.isNotBlank() && !receiveBand.equals(downBand, true))) return filled
    return filled.copy(
        txFrequencyHz = if (txFrequencyHz == null && band.isBlank()) up else txFrequencyHz,
        rxFrequencyHz = if (rxFrequencyHz == null && rxBand.isBlank()) down else rxFrequencyHz,
        band = if (txFrequencyHz == null && band.isBlank()) upBand else txBand,
        rxBand = if (rxFrequencyHz == null && rxBand.isBlank()) downBand else receiveBand
    )
}
