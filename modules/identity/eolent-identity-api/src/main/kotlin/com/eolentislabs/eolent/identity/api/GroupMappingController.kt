package com.eolentislabs.eolent.identity.api

import com.eolentislabs.eolent.identity.application.GroupMappingReport
import com.eolentislabs.eolent.identity.application.GroupMappingReports
import com.eolentislabs.eolent.web.openapi.ApiNotNull
import com.eolentislabs.eolent.web.security.EolentOperation
import com.fasterxml.jackson.annotation.JsonInclude
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.RestController
import java.time.Instant

/** One mapping row in the report of the mapping. */
@JsonInclude(JsonInclude.Include.NON_NULL)
public data class GroupMappingRowResponse(
    val group: String,
    val role: String,
    val scope: String,
    val holders: Int,
    @ApiNotNull val tenantsWithoutRole: Int? = null,
    @ApiNotNull val lastSeenAt: Instant? = null,
)

/** A group that tokens carried and no row maps. */
public data class UnmappedGroupResponse(
    val name: String,
    val tokens: Long,
    val lastSeenAt: Instant,
)

/** Tokens without the groups claim. */
@JsonInclude(JsonInclude.Include.NON_NULL)
public data class TokensWithoutGroupsResponse(
    val claim: String,
    val count: Long,
    @ApiNotNull val lastSeenAt: Instant? = null,
)

/** One row of the external source's mapping in the report. */
@JsonInclude(JsonInclude.Include.NON_NULL)
public data class ExternalGrantRowResponse(
    val resource: String,
    val verb: String,
    val scope: String,
    val grants: List<String>,
    val answers: Long,
    @ApiNotNull val lastAllowedAt: Instant? = null,
)

/** The report of the mapping: what tokens carried over the last 90 days. It never says what exists at the company. */
@JsonInclude(JsonInclude.Include.NON_NULL)
public data class GroupMappingResponse(
    val since: Instant,
    val windowDays: Int,
    val rows: List<GroupMappingRowResponse>,
    val unmappedGroups: List<UnmappedGroupResponse>,
    val unmappedTruncated: Boolean,
    val tokensWithoutGroups: TokensWithoutGroupsResponse,
    @ApiNotNull val externalGrants: List<ExternalGrantRowResponse>? = null,
)

/** The host operation that reports what the mapping of groups, and of the external source's permissions, matched. */
@RestController
public class GroupMappingController(
    private val reports: GroupMappingReports,
) {
    @GetMapping("/api/v1/group-mapping")
    @EolentOperation("identityGroupMappingGet")
    public fun get(): GroupMappingResponse {
        val report = reports.get()
        return GroupMappingResponse(
            report.since,
            GroupMappingReport.WINDOW_DAYS,
            report.rows.map {
                GroupMappingRowResponse(it.group, it.role, it.scope.name.lowercase(), it.holders, it.tenantsWithoutRole, it.lastSeenAt)
            },
            report.unmappedGroups.map { UnmappedGroupResponse(it.name, it.tokens, it.lastSeenAt) },
            report.unmappedTruncated,
            TokensWithoutGroupsResponse(
                report.tokensWithoutGroups.claim,
                report.tokensWithoutGroups.count,
                report.tokensWithoutGroups.lastSeenAt,
            ),
            report.externalGrants?.map {
                ExternalGrantRowResponse(it.resource, it.verb, it.scope.name.lowercase(), it.grants, it.answers, it.lastAllowedAt)
            },
        )
    }
}
