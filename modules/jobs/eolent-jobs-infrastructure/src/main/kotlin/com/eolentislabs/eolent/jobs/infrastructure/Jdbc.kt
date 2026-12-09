package com.eolentislabs.eolent.jobs.infrastructure

import org.springframework.jdbc.core.simple.JdbcClient

internal fun JdbcClient.StatementSpec.args(vararg values: Any?): JdbcClient.StatementSpec = params(values.toList())
