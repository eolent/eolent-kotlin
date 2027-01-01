package com.eolentislabs.eolent.web.api

/**
 * Marks a read of records that another application also writes (hub ADR 0018): the API description says
 * `x-eolent-imported: true`, so a client can say that the other application's changes are not in the history.
 */
@Target(AnnotationTarget.FUNCTION)
@Retention(AnnotationRetention.RUNTIME)
@MustBeDocumented
public annotation class EolentImported
