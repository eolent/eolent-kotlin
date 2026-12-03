package com.eolentislabs.eolent.data.contract

import com.eolentislabs.eolent.kernel.settings.SettingKey
import com.eolentislabs.eolent.kernel.settings.SettingLevel
import com.eolentislabs.eolent.kernel.settings.SettingStore
import org.junit.jupiter.api.BeforeEach
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import tools.jackson.databind.node.JsonNodeFactory
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** The shared data contract of the setting store: one value per setting and level, replaced by a write, removed on its own. */
@SpringBootTest(classes = [ContractApp::class])
class SettingStoreContractTest
    @Autowired
    constructor(
        private val store: SettingStore,
        private val jdbc: JdbcTemplate,
    ) {
        private val json = JsonNodeFactory.instance
        private val tenant = UUID.randomUUID()
        private val user = UUID.randomUUID()
        private val name = "Contract.Setting"

        @BeforeEach
        fun clear() {
            jdbc.update("delete from eolent_setting")
        }

        @Test
        fun `each level keeps its own value, and a write replaces only its own`() {
            val global = SettingKey(name, SettingLevel.GLOBAL, null, null)
            val ofTenant = SettingKey(name, SettingLevel.TENANT, tenant, null)
            val ofUser = SettingKey(name, SettingLevel.USER, tenant, user)
            assertNull(store.get(global))
            store.set(global, json.stringNode("en"))
            store.set(ofTenant, json.stringNode("cs"))
            store.set(ofUser, json.objectNode().put("text", "Žluťoučký kůň").put("count", 3))
            assertEquals("en", store.get(global)?.stringValue())
            assertEquals("cs", store.get(ofTenant)?.stringValue())
            assertEquals(3, store.get(ofUser)?.get("count")?.intValue())
            assertEquals("Žluťoučký kůň", store.get(ofUser)?.get("text")?.stringValue())
            store.set(ofTenant, json.stringNode("de"))
            assertEquals("de", store.get(ofTenant)?.stringValue())
            assertEquals("en", store.get(global)?.stringValue())
            assertNull(store.get(SettingKey(name, SettingLevel.TENANT, UUID.randomUUID(), null)), "another tenant has none")
            store.remove(ofTenant)
            assertNull(store.get(ofTenant))
            assertEquals("en", store.get(global)?.stringValue())
            assertEquals(2, jdbc.queryForObject("select count(*) from eolent_setting", Int::class.java))
        }

        companion object {
            @JvmStatic
            @DynamicPropertySource
            fun database(registry: DynamicPropertyRegistry) = ContractDatabase.register(registry)
        }
    }
