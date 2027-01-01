package com.eolentislabs.eolent.web.api

/**
 * Marks the handler of an operation whose rules can answer a warning (hub `spec/warnings.md`): the OpenAPI description
 * says that it takes the keys in `Eolent-Confirm`.
 */
@Target(AnnotationTarget.FUNCTION)
@Retention(AnnotationRetention.RUNTIME)
public annotation class EolentWarns
