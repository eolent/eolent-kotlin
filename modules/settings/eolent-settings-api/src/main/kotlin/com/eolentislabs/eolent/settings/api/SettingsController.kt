package com.eolentislabs.eolent.settings.api

import com.eolentislabs.eolent.kernel.errors.PlatformErrors
import com.eolentislabs.eolent.kernel.errors.ProblemLocation
import com.eolentislabs.eolent.kernel.errors.ValidationException
import com.eolentislabs.eolent.kernel.manifest.ManifestValue
import com.eolentislabs.eolent.settings.application.SettingView
import com.eolentislabs.eolent.settings.application.SettingsService
import com.eolentislabs.eolent.web.openapi.ApiRequired
import com.eolentislabs.eolent.web.security.EolentOperation
import com.fasterxml.jackson.annotation.JsonInclude
import com.fasterxml.jackson.annotation.JsonProperty
import io.swagger.v3.oas.annotations.media.Content
import io.swagger.v3.oas.annotations.media.Schema
import org.springframework.http.HttpStatus
import org.springframework.web.bind.annotation.DeleteMapping
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PutMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.ResponseStatus
import org.springframework.web.bind.annotation.RestController
import tools.jackson.databind.JsonNode
import tools.jackson.databind.node.JsonNodeFactory
import java.time.Instant
import io.swagger.v3.oas.annotations.parameters.RequestBody as SwaggerRequestBody

/**
 * A setting (hub `spec/settings.md` section 3). A secret has `isSet` and, when set, `updatedAt`, and never `value`; any
 * other setting has the `value` that applies at the operation's level and `isSet` for exactly that level.
 */
public data class SettingResponse(
    val name: String,
    /** `boolean`, `integer`, `number`, `string` or `secret`. */
    val valueType: String,
    /** `global`, `tenant` or `user`. */
    val scope: String,
    @field:JsonInclude(JsonInclude.Include.NON_NULL)
    @field:Schema(description = "The value that applies; absent for a secret setting.")
    @ApiRequired
    val value: JsonNode?,
    // Named explicitly: Jackson would call a Kotlin `is` property `set`.
    @get:JsonProperty("isSet")
    val isSet: Boolean,
    @field:JsonInclude(JsonInclude.Include.NON_NULL)
    val updatedAt: Instant?,
)

/** The settings, all on one page. */
public data class SettingListResponse(
    val items: List<SettingResponse>,
    val nextCursor: String?,
)

/** The body of a write: the value, of the setting's type. */
public data class SetSettingBody(
    val value: Any?,
)

/** The operations of the settings module: the tenant's values and, for host principals, the deployment's. */
@RestController
public class SettingsController(
    private val service: SettingsService,
) {
    @GetMapping("/api/v1/settings")
    @EolentOperation("settingsSettingsList")
    public fun list(): SettingListResponse = SettingListResponse(service.list(host = false).map(::show), null)

    @GetMapping("/api/v1/settings/{settingName}")
    @EolentOperation("settingsSettingsGet")
    public fun get(
        @PathVariable settingName: String,
    ): SettingResponse = show(service.get(settingName, host = false))

    @PutMapping("/api/v1/settings/{settingName}")
    @EolentOperation("settingsSettingsSet")
    public fun set(
        @PathVariable settingName: String,
        @SwaggerRequestBody(content = [Content(schema = Schema(implementation = SetSettingBody::class))])
        @RequestBody(required = false) body: JsonNode?,
    ): SettingResponse = show(service.set(settingName, host = false, value = value(body)))

    @DeleteMapping("/api/v1/settings/{settingName}")
    @EolentOperation("settingsSettingsClear")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public fun clear(
        @PathVariable settingName: String,
    ) {
        service.clear(settingName, host = false)
    }

    @GetMapping("/api/v1/host-settings")
    @EolentOperation("settingsHostSettingsList")
    public fun hostList(): SettingListResponse = SettingListResponse(service.list(host = true).map(::show), null)

    @GetMapping("/api/v1/host-settings/{settingName}")
    @EolentOperation("settingsHostSettingsGet")
    public fun hostGet(
        @PathVariable settingName: String,
    ): SettingResponse = show(service.get(settingName, host = true))

    @PutMapping("/api/v1/host-settings/{settingName}")
    @EolentOperation("settingsHostSettingsSet")
    public fun hostSet(
        @PathVariable settingName: String,
        @SwaggerRequestBody(content = [Content(schema = Schema(implementation = SetSettingBody::class))])
        @RequestBody(required = false) body: JsonNode?,
    ): SettingResponse = show(service.set(settingName, host = true, value = value(body)))

    @DeleteMapping("/api/v1/host-settings/{settingName}")
    @EolentOperation("settingsHostSettingsClear")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public fun hostClear(
        @PathVariable settingName: String,
    ) {
        service.clear(settingName, host = true)
    }
}

// The body is `{ "value": ... }`; anything else, an empty body included, is 400 at /value.
private fun value(body: JsonNode?): JsonNode =
    body?.takeIf { it.isObject }?.get("value")
        ?: throw ValidationException.of(PlatformErrors.Items.REQUIRED, ProblemLocation.Pointer("/value"))

private fun show(view: SettingView): SettingResponse =
    SettingResponse(
        name = view.setting.name,
        valueType =
            view.setting.valueType.name
                .lowercase(),
        scope =
            view.setting.scope.name
                .lowercase(),
        value = view.value?.let(::json),
        isSet = view.isSet,
        updatedAt = view.updatedAt,
    )

private fun json(value: ManifestValue): JsonNode =
    when (value) {
        is ManifestValue.Bool -> JsonNodeFactory.instance.booleanNode(value.value)
        is ManifestValue.Integer -> JsonNodeFactory.instance.numberNode(value.value)
        is ManifestValue.Number -> JsonNodeFactory.instance.numberNode(value.value)
        is ManifestValue.Text -> JsonNodeFactory.instance.stringNode(value.value)
    }
