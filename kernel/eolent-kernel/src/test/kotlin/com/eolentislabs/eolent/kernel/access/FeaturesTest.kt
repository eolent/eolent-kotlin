package com.eolentislabs.eolent.kernel.access

import com.eolentislabs.eolent.kernel.errors.PlatformErrors
import com.eolentislabs.eolent.kernel.errors.PlatformException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class FeaturesTest {
    private val twoFactor = FeatureName("Identity.TwoFactor")
    private val seats = FeatureName("Identity.Seats")
    private val plan = FeatureName("Billing.Plan")
    private val reports = FeatureName("Reports.Enabled")
    private val catalog =
        FeatureCatalog(
            listOf(
                FeatureDefinition(twoFactor, FeatureValueType.BOOLEAN, FeatureValue.Bool(true)),
                FeatureDefinition(seats, FeatureValueType.INTEGER),
                FeatureDefinition(plan, FeatureValueType.STRING, FeatureValue.Text("free")),
                FeatureDefinition(reports, FeatureValueType.BOOLEAN),
            ),
        )

    @Test
    fun `override, then default, then false, 0 or empty`() {
        assertEquals(FeatureValue.Bool(false), catalog.valueOf(twoFactor, FeatureValue.Bool(false)))
        assertEquals(FeatureValue.Bool(true), catalog.valueOf(twoFactor, null))
        assertEquals(FeatureValue.Integer(0), catalog.valueOf(seats, null))
        assertEquals(FeatureValue.Bool(false), catalog.valueOf(reports, null))
        assertEquals(
            listOf(plan, seats, twoFactor, reports).map { it.value },
            catalog.effective(emptyMap()).keys.map { it.value },
        )
    }

    @Test
    fun `values and defaults must have the declared type`() {
        assertFailsWith<IllegalArgumentException> { FeatureDefinition(seats, FeatureValueType.INTEGER, FeatureValue.Text("x")) }
        assertFailsWith<IllegalArgumentException> { catalog.valueOf(seats, FeatureValue.Bool(true)) }
        assertFailsWith<IllegalArgumentException> { catalog.valueOf(FeatureName("Nope.Never"), null) }
    }

    @Test
    fun `a boolean feature that is off gates the operation with FeatureDisabled`() {
        catalog.requireEnabled(twoFactor, null)
        val e = assertFailsWith<PlatformException> { catalog.requireEnabled(reports, null) }
        assertEquals(PlatformErrors.FEATURE_DISABLED, e.type)
        assertFailsWith<IllegalArgumentException> { catalog.requireEnabled(seats, null) }
    }
}
