package com.rtbishop.look4sat.core.domain.logbook

import com.rtbishop.look4sat.core.domain.model.NominalFrequencies
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class QsoBandRecoveryTest {
    private val pair = NominalFrequencies(145_925_000L, 436_888_000L)
    private val missing = QsoRecord(
        id = 42L, startUtcMillis = 1_700_000_000_000L,
        theirCallsign = "BI3BXB", myCallsign = "BA7OPF", myGrid = "OL55",
        satelliteName = "SO-131", status = QsoStatus.COMPLETE
    )

    @Test fun fillsOnlyMissingFieldsAndKeepsIdentity() {
        val repaired = missing.recoverMissingBands(pair)
        assertEquals(missing.copy(txFrequencyHz = 145_925_000L, rxFrequencyHz = 436_888_000L,
            band = "2M", rxBand = "70CM"), repaired)
        assertEquals(repaired, repaired.recoverMissingBands(pair))
    }

    @Test fun existingFrequencyIsPreservedAndBandDerived() {
        val original = missing.copy(txFrequencyHz = 145_927_000L)
        val fixed = original.recoverMissingBands(pair)
        assertEquals(145_927_000L, fixed.txFrequencyHz)
        assertEquals("2M", fixed.band)
        assertEquals("70CM", fixed.rxBand)
    }

    @Test fun existingBandWithoutFrequencyIsNotInvented() {
        val original = missing.copy(band = "2M")
        assertEquals(original.copy(rxFrequencyHz = 436_888_000L, rxBand = "70CM"),
            original.recoverMissingBands(pair))
    }

    @Test fun noGuessForAmbiguousLinearOrConflictingPair() {
        assertEquals(missing, missing.recoverMissingBands())
        val cw = missing.copy(mode = "CW")
        assertEquals(cw, cw.recoverMissingBands(pair))
        val conflict = missing.copy(rxBand = "2M")
        assertEquals(conflict, conflict.recoverMissingBands(pair))
    }

    @Test fun uploadedConfirmedAndRemoteOwnedRowsStayUnchanged() {
        listOf(missing.copy(lotwUploaded = true), missing.copy(lotwConfirmed = true),
            missing.copy(wavelogUploaded = true), missing.copy(syncOrigin = "WAVELOG|server"),
            missing.copy(status = QsoStatus.DRAFT)).forEach {
            assertEquals(it, it.recoverMissingBands(pair))
        }
    }

    @Test fun adifDerivesBandsWithoutChangingStoredRecord() {
        val record = missing.copy(txFrequencyHz = 145_925_000L, rxFrequencyHz = 436_888_000L)
        val adif = AdifCodec.encode(listOf(record))
        assertTrue(adif.contains("<BAND:2>2M"))
        assertTrue(adif.contains("<BAND_RX:4>70CM"))
        assertEquals("", record.band)
    }
}
