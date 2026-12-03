package com.eolentislabs.eolent.localization.application

import com.eolentislabs.eolent.kernel.localization.DefaultCultures
import com.eolentislabs.eolent.kernel.localization.MessageLocalizer
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals

class LocalizationResourcesServiceTest {
    private val unreadable =
        object : DefaultCultures {
            override fun deploymentDefault(): String = throw IllegalStateException("The setting store is down.")

            override fun tenantDefault(tenantId: UUID): String? = throw IllegalStateException("The setting store is down.")
        }

    @Test
    fun `the resources are served in en when the deployment default cannot be read`() {
        val result = LocalizationResourcesService(MessageLocalizer(emptyList()), unreadable).get("de")
        assertEquals("en", result.resources.culture)
    }
}
