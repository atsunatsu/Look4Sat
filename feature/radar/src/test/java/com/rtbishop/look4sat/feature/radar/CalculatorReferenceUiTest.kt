package com.rtbishop.look4sat.feature.radar

import androidx.compose.foundation.layout.width
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.dp
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.text.AnnotatedString
import com.rtbishop.look4sat.core.domain.model.SatRadio
import com.rtbishop.look4sat.core.domain.predict.OrbitalPos
import com.rtbishop.look4sat.core.domain.utility.CalculatorFrequencyAnchor
import com.rtbishop.look4sat.core.domain.utility.CalculatorReference
import com.rtbishop.look4sat.core.domain.utility.CalculatorTuning
import com.rtbishop.look4sat.core.domain.utility.DopplerFrequencyCalculator as DopplerFrequencyMath
import com.rtbishop.look4sat.core.domain.utility.TransponderMapper
import com.rtbishop.look4sat.core.domain.utility.frequencies
import com.rtbishop.look4sat.core.domain.utility.withCalculatorReference
import com.rtbishop.look4sat.core.presentation.MainTheme
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.withContext
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk=[34],qualifiers="en-w411dp-h891dp-port")
class CalculatorReferenceUiTest {
    @get:Rule val compose=createComposeRule()
    private val radio=SatRadio("linear","Linear Transponder",true,435000000,435100000,"USB",
        145900000,146000000,"USB",true,12345)

    // Keep normal Compose recomposition enabled. Only the preview delay uses virtual time,
    // so a UI assertion cannot accidentally advance the 500 ms timeout.
    private class PreviewClock {
        private val scheduler = TestCoroutineScheduler()
        private val dispatcher = StandardTestDispatcher(scheduler)

        suspend fun waitFor(millis: Long) = withContext(dispatcher) { delay(millis) }

        fun advanceBy(millis: Long) {
            scheduler.advanceTimeBy(millis)
            scheduler.runCurrent()
        }
    }

    @Test fun trackingCalculatorKeepsAnchorAndOffsetLabelsOnOneLineAtNarrowWidth() {
        compose.setContent {
            MainTheme(isDarkTheme = false) {
                DopplerFrequencyCalculator(
                    radio,
                    OrbitalPos(),
                    modifier = Modifier.width(288.dp)
                )
            }
        }

        for (label in listOf("TX", "RX", "SAT", "Offset (kHz)")) {
            val layouts = mutableListOf<TextLayoutResult>()
            compose.onNodeWithText(label, useUnmergedTree = true)
                .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { action ->
                    assertTrue(action(layouts))
                }
            val layout = layouts.single()
            assertEquals("$label must stay on one line", 1, layout.lineCount)
            assertFalse(
                "$label must not be clipped (size=${layout.size}, font=${layout.layoutInput.style.fontSize})",
                layout.hasVisualOverflow
            )
        }
    }

    @Test fun offsetLabelStaysInUpperLeftCutoutWhenEmptyAndEdited() {
        val offset = mutableStateOf("")
        compose.setContent {
            MainTheme(isDarkTheme = false) {
                DopplerFrequencyCalculator(
                    radio,
                    OrbitalPos(),
                    offsetKHz = offset.value,
                    onOffsetChange = { offset.value = it },
                    modifier = Modifier.width(288.dp)
                )
            }
        }
        val input = compose.onNodeWithTag("cwCalculatorOffsetInput", useUnmergedTree = true)
        val label = compose.onNodeWithTag("cwCalculatorOffsetLabel", useUnmergedTree = true)
        fun assertCutoutPosition() {
            val fieldBounds = input.fetchSemanticsNode().boundsInRoot
            val labelBounds = label.fetchSemanticsNode().boundsInRoot
            assertTrue("Offset label must be near the top border",
                labelBounds.center.y <= fieldBounds.top + fieldBounds.height / 4f)
            assertTrue("Offset label must start on the left",
                labelBounds.left < fieldBounds.center.x)
        }
        assertCutoutPosition()
        input.performTextInput("2.5")
        compose.runOnIdle { assertEquals("2.5", offset.value) }
        assertCutoutPosition()
        input.performTextClearance()
        compose.runOnIdle { assertEquals("", offset.value) }
        assertCutoutPosition()
    }

    private fun exercise(nominal: Boolean) {
        val reference=mutableStateOf(CalculatorReference(145962000,435057000,2500))
        val position=mutableStateOf(OrbitalPos())
        val tunings=mutableListOf<CalculatorTuning>()
        var pair=0L to 0L
        compose.setContent {
            MainTheme(isDarkTheme=nominal) {
                DopplerFrequencyCalculator(radio,position.value,offsetKHz="2.5",
                    initialTxBaseHz=reference.value.txHz,reference=reference.value,
                    displayNominalFrequencies=nominal,onFrequencyChange={tx,rx->pair=tx to rx},
                    onTuningChange={tunings+=it})
            }
        }
        val format=if(nominal) "%.4f" else "%.6f"
        fun assertFrequency(tag: String, hz: Long) {
            compose.onNodeWithTag(tag).assertTextEquals(String.format(java.util.Locale.ENGLISH,format,hz/1e6))
        }
        assertFrequency("calculatorTxFrequency",145962000)
        assertFrequency("calculatorRxFrequency",435057000)
        compose.runOnIdle { reference.value=CalculatorReference(145965000,435059000,2500) }
        assertFrequency("calculatorTxFrequency",145965000)
        assertFrequency("calculatorRxFrequency",435059000)
        compose.runOnIdle { assertTrue(tunings.isEmpty()) }
        compose.onAllNodesWithText("+").onFirst().performClick()
        compose.runOnIdle {
            val tuning=tunings.single()
            assertEquals(reference.value,tuning.reference)
            if(nominal) assertEquals(CalculatorFrequencyAnchor.SATELLITE,tuning.anchor)
            val expected=tuning.frequencies(radio,position.value,2500)!!
            assertEquals(expected.txHz,pair.first)
            assertTrue(kotlin.math.abs(expected.rxHz-pair.second)<=2)
        }
        if(nominal) {
            val chosen=pair.first
            compose.runOnIdle { position.value=OrbitalPos(distanceRate=7.0) }
            assertFrequency("calculatorTxFrequency",chosen)
            compose.waitUntil(timeoutMillis=3000) {
                pair.first==tunings.single().frequencies(radio,position.value,2500)!!.txHz
            }
            compose.runOnIdle {
                val expected=tunings.single().frequencies(radio,position.value,2500)!!
                assertEquals(expected.txHz,pair.first)
                assertTrue(kotlin.math.abs(expected.rxHz-pair.second)<=2)
            }
        }
    }

    @Test fun trackingCalculatorUpdatesBothReferencesWithoutAutomaticallyRetuning()=exercise(false)
    @Test fun cwCalculatorUsesTheSameReferencesAndKeepsNominalTuningAcrossDopplerChanges()=exercise(true)

    @Test fun satelliteModePreviewsNominalFrequenciesAndDebouncesTheReturnToDoppler() {
        val previewClock = PreviewClock()
        val reference = CalculatorReference(145962000, 435057000, 2500)
        val position = mutableStateOf(OrbitalPos(distanceRate = 7.0))
        val tunings = mutableListOf<CalculatorTuning>()
        var pair = 0L to 0L
        compose.setContent {
            MainTheme(isDarkTheme = false) {
                DopplerFrequencyCalculator(
                    radio,
                    position.value,
                    offsetKHz = "2.5",
                    initialTxBaseHz = reference.txHz,
                    reference = reference,
                    onFrequencyChange = { tx, rx -> pair = tx to rx },
                    onTuningChange = { tunings += it },
                    satellitePreviewDelay = previewClock::waitFor
                )
            }
        }
        compose.waitForIdle()

        val calibrated = radio.withCalculatorReference(reference)!!
        val initial = CalculatorTuning(
            radio.uuid, CalculatorFrequencyAnchor.SATELLITE, reference.txHz, reference
        ).frequencies(radio, position.value, 2500)!!
        val nominalTxLow = calibrated.uplinkLow!!
        val nominalTxHigh = calibrated.uplinkHigh!!
        val nominalRxLow = minOf(calibrated.downlinkLow!!, calibrated.downlinkHigh!!) + 2500L
        val nominalRxHigh = maxOf(calibrated.downlinkLow!!, calibrated.downlinkHigh!!) + 2500L
        fun nominalRxFor(txHz: Long) =
            (TransponderMapper.mapUplinkToDownlink(txHz, calibrated) ?: error("Invalid transponder mapping")) + 2500L
        val groundTx = DopplerFrequencyMath.groundUplinkRange(calibrated, position.value)!!
        val groundRx = DopplerFrequencyMath.groundDownlinkRangeWithOffset(
            calibrated, position.value, 2500
        )!!

        fun assertCenter(tag: String, hz: Long) {
            val expected = String.format(java.util.Locale.ENGLISH, "%.6f", hz / 1_000_000.0)
            compose.onNodeWithTag(tag).assertTextEquals(expected)
        }
        fun assertEdge(tag: String, hz: Long) {
            compose.onNodeWithTag(tag).assertTextEquals(
                String.format(java.util.Locale.ENGLISH, "%.4f", hz / 1_000_000.0)
            )
        }

        assertCenter("calculatorTxFrequency", initial.txHz)
        assertCenter("calculatorRxFrequency", initial.rxHz)
        assertEdge("calculatorTxLow", groundTx.first)
        assertEdge("calculatorTxHigh", groundTx.last)
        assertEdge("calculatorRxLow", groundRx.first)
        assertEdge("calculatorRxHigh", groundRx.last)

        compose.onNodeWithTag("calculatorSatelliteMode").performClick()
        compose.waitForIdle()
        // Selecting SAT changes the anchor, not the readout. The preview starts on adjustment.
        assertCenter("calculatorTxFrequency", initial.txHz)
        assertCenter("calculatorRxFrequency", initial.rxHz)

        compose.onNodeWithTag("calculatorTxIncrease").performClick()
        compose.waitForIdle()
        val first = CalculatorTuning(
            radio.uuid, CalculatorFrequencyAnchor.SATELLITE, reference.txHz + 1_000L, reference
        ).frequencies(radio, position.value, 2500)!!
        assertCenter("calculatorTxFrequency", first.nominalTxHz)
        assertCenter("calculatorRxFrequency", nominalRxFor(first.nominalTxHz))
        assertEdge("calculatorTxLow", nominalTxLow)
        assertEdge("calculatorTxHigh", nominalTxHigh)
        assertEdge("calculatorRxLow", nominalRxLow)
        assertEdge("calculatorRxHigh", nominalRxHigh)

        // A second adjustment restarts the 500 ms timer instead of allowing the first one to expire.
        previewClock.advanceBy(300)
        // Use the RX increment this time; an inverted transponder must move to the
        // corresponding point in the opposite direction on the TX passband.
        compose.onNodeWithTag("calculatorRxIncrease").performClick()
        compose.waitForIdle()
        val secondNominalRx = nominalRxFor(first.nominalTxHz) + 1_000L
        val secondNominalTx = TransponderMapper.mapDownlinkToUplink(
            secondNominalRx - 2500L, calibrated
        )!!
        val second = CalculatorTuning(
            radio.uuid, CalculatorFrequencyAnchor.SATELLITE, secondNominalTx, reference
        ).frequencies(radio, position.value, 2500)!!
        assertCenter("calculatorTxFrequency", second.nominalTxHz)
        assertCenter("calculatorRxFrequency", nominalRxFor(second.nominalTxHz))

        compose.runOnIdle {
            assertEquals(second.txHz, pair.first)
            assertEquals(second.rxHz, pair.second)
        }
        previewClock.advanceBy(499)
        assertCenter("calculatorTxFrequency", second.nominalTxHz)
        assertCenter("calculatorRxFrequency", nominalRxFor(second.nominalTxHz))
        previewClock.advanceBy(1)
        compose.waitUntil(timeoutMillis = 3_000) {
            compose.onAllNodesWithText(
                String.format(java.util.Locale.ENGLISH, "%.6f", second.txHz / 1_000_000.0)
            ).fetchSemanticsNodes().isNotEmpty()
        }
        assertCenter("calculatorTxFrequency", second.txHz)
        assertCenter("calculatorRxFrequency", second.rxHz)
        assertEdge("calculatorTxLow", groundTx.first)
        assertEdge("calculatorTxHigh", groundTx.last)
        assertEdge("calculatorRxLow", groundRx.first)
        assertEdge("calculatorRxHigh", groundRx.last)
        compose.runOnIdle {
            assertEquals(second.txHz, pair.first)
            assertEquals(second.rxHz, pair.second)
            assertEquals(CalculatorFrequencyAnchor.SATELLITE, tunings.last().anchor)
        }
    }

    @Test fun satelliteModeSliderAdjustsTheSamePassbandPointInSatelliteFrequencies() {
        val previewClock = PreviewClock()
        val reference = CalculatorReference(145962000, 435057000, 2500)
        val position = mutableStateOf(OrbitalPos(distanceRate = 7.0))
        val tunings = mutableListOf<CalculatorTuning>()
        val calibrated = radio.withCalculatorReference(reference)!!
        fun nominalRxFor(txHz: Long) =
            (TransponderMapper.mapUplinkToDownlink(txHz, calibrated) ?: error("Invalid transponder mapping")) + 2500L
        compose.setContent {
            MainTheme(isDarkTheme = false) {
                DopplerFrequencyCalculator(
                    radio,
                    position.value,
                    offsetKHz = "2.5",
                    initialTxBaseHz = reference.txHz,
                    reference = reference,
                    onTuningChange = { tunings += it },
                    satellitePreviewDelay = previewClock::waitFor
                )
            }
        }
        compose.waitForIdle()
        compose.onNodeWithTag("calculatorSatelliteMode").performClick()
        compose.waitForIdle()
        compose.onNodeWithTag("calculatorTxSlider").performSemanticsAction(SemanticsActions.SetProgress) {
            it(0.75f)
        }
        compose.waitForIdle()

        val tuning = tunings.last()
        assertEquals(CalculatorFrequencyAnchor.SATELLITE, tuning.anchor)
        assertTrue(tuning.frequencyHz != reference.txHz)
        val expected = tuning.frequencies(radio, position.value, 2500)!!
        val expectedTxText = String.format(
            java.util.Locale.ENGLISH, "%.6f", expected.nominalTxHz / 1_000_000.0
        )
        compose.onNodeWithTag("calculatorTxFrequency").assertTextEquals(expectedTxText)
        val expectedSliderTx = snapCalculatorFrequency(
            calibrated.uplinkLow!! + ((calibrated.uplinkHigh!! - calibrated.uplinkLow!!) * 0.75).toLong(),
            1_000L
        )
        assertEquals(expectedSliderTx, tuning.frequencyHz)
        compose.onNodeWithTag("calculatorRxFrequency").assertTextEquals(
            String.format(
                java.util.Locale.ENGLISH,
                "%.6f",
                nominalRxFor(expected.nominalTxHz) / 1_000_000.0
            )
        )
    }

    @Test fun cwStepSelectorSupportsQuarterKilohertzAndSnapsTheVisibleFrequency() {
        val step = mutableLongStateOf(1_000L)
        val reference = CalculatorReference(145962000, 435057000)
        compose.setContent {
            MainTheme(isDarkTheme = true) {
                DopplerFrequencyCalculator(
                    radio, OrbitalPos(), initialTxBaseHz = reference.txHz,
                    reference = reference, displayNominalFrequencies = true,
                    frequencyStepHz = step.longValue,
                    onFrequencyStepChange = { step.longValue = it }
                )
            }
        }
        compose.onNodeWithTag("calculatorTxFrequency").assertTextEquals("145.962")
        compose.onNodeWithTag("cwCalculatorStepSelector").performClick()
        compose.onNodeWithTag("cwCalculatorStepOption250").performClick()
        compose.onNodeWithTag("calculatorTxFrequency").assertTextEquals("145.96200")
        compose.onAllNodesWithText("+").onFirst().performClick()
        compose.onNodeWithTag("calculatorTxFrequency").assertTextEquals("145.96225")
        compose.onNodeWithTag("cwCalculatorStepSelector").performClick()
        compose.onNodeWithTag("cwCalculatorStepOption5000").performClick()
        compose.onNodeWithTag("calculatorTxFrequency").assertTextEquals("145.960")
        compose.runOnIdle { assertEquals(5_000L, step.longValue) }
    }

    @Test fun cwOffsetStepperChangesOffsetAndRecalculatesTheDownlink() {
        val offset = mutableStateOf("2.5")
        val pair = mutableStateOf(0L to 0L)
        compose.setContent {
            MainTheme(isDarkTheme = true) {
                DopplerFrequencyCalculator(
                    radio, OrbitalPos(),
                    offsetKHz = offset.value,
                    onOffsetChange = { offset.value = it },
                    initialTxBaseHz = 145962000,
                    reference = CalculatorReference(145962000, 435057000, 2500),
                    displayNominalFrequencies = true,
                    onFrequencyChange = { tx, rx -> pair.value = tx to rx },
                    onFrequencyStepChange = {}
                )
            }
        }
        compose.onNodeWithTag("cwCalculatorOffsetInput").assert(SemanticsMatcher.expectValue(SemanticsProperties.EditableText, AnnotatedString("2.5")))
        compose.onNodeWithTag("cwCalculatorOffsetIncrease").performClick()
        compose.onNodeWithTag("cwCalculatorOffsetInput").assert(SemanticsMatcher.expectValue(SemanticsProperties.EditableText, AnnotatedString("2.6")))
        compose.onNodeWithTag("calculatorRxFrequency").assertTextEquals("435.0571")
        compose.waitUntil(timeoutMillis = 3_000) { pair.value.second == 435057100L }
        compose.runOnIdle { assertEquals(435057100L, pair.value.second) }

        compose.onNodeWithTag("cwCalculatorOffsetDecrease").performClick()
        compose.onNodeWithTag("cwCalculatorOffsetInput").assert(SemanticsMatcher.expectValue(SemanticsProperties.EditableText, AnnotatedString("2.5")))
        compose.onNodeWithTag("calculatorRxFrequency").assertTextEquals("435.0570")
        compose.waitUntil(timeoutMillis = 3_000) { pair.value.second == 435057000L }
    }

    @Test fun offsetStepperUsesExactTenthKilohertzStepsAndClampsAtTheLimits() {
        assertEquals("0.1", adjustCalculatorOffset("", increase = true))
        assertEquals("-0.1", adjustCalculatorOffset("", increase = false))
        assertEquals("2.6", adjustCalculatorOffset("2.5", increase = true))
        assertEquals("2.4", adjustCalculatorOffset("2.5", increase = false))
        assertEquals("10000", adjustCalculatorOffset("9999.9", increase = true))
        assertEquals("-10000", adjustCalculatorOffset("-9999.9", increase = false))
    }

    @Test fun calculatorStepRoundingSupportsEveryCwStep() {
        for ((step, _) in CW_CALCULATOR_FREQUENCY_STEPS) {
            val snapped = snapCalculatorFrequency(145_962_310L, step)
            assertEquals(0L, snapped % step)
            assertTrue(kotlin.math.abs(snapped - 145_962_310L) <= step / 2)
        }
    }

    @Test fun reopeningTrackingCalculatorAfterEditingBasesDoesNotRestoreTheOldFrequencies() {
        val visible=mutableStateOf(true)
        val reference=mutableStateOf(CalculatorReference(145962000,435057000))
        compose.setContent {
            val holder=rememberSaveableStateHolder()
            MainTheme(isDarkTheme=false) {
                if(visible.value) holder.SaveableStateProvider("calculator") {
                    DopplerFrequencyCalculator(radio,OrbitalPos(),reference=reference.value,
                        initialTxBaseHz=reference.value.txHz)
                }
            }
        }
        compose.onNodeWithTag("calculatorTxFrequency").assertTextEquals("145.962000")
        compose.onAllNodesWithText("+").onFirst().performClick()
        compose.onNodeWithTag("calculatorTxFrequency").assertTextEquals("145.963000")
        compose.runOnIdle { visible.value=false }
        compose.runOnIdle {
            reference.value=CalculatorReference(145965000,435059000)
            visible.value=true
        }
        compose.onNodeWithTag("calculatorTxFrequency").assertTextEquals("145.965000")
        compose.onNodeWithTag("calculatorRxFrequency").assertTextEquals("435.059000")
    }
}
