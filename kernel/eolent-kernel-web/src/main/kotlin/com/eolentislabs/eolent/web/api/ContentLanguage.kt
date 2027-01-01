package com.eolentislabs.eolent.web.api

import com.eolentislabs.eolent.kernel.errors.PlatformErrors
import com.eolentislabs.eolent.kernel.errors.ProblemLocation
import com.eolentislabs.eolent.kernel.errors.ValidationException
import com.eolentislabs.eolent.kernel.errors.ValidationItem
import com.eolentislabs.eolent.kernel.localization.Cultures
import jakarta.servlet.http.HttpServletRequest

/** Declares the `language` query parameter of a read of one record; a list says `translated` in [EolentList]. */
@Target(AnnotationTarget.FUNCTION)
@Retention(AnnotationRetention.RUNTIME)
@MustBeDocumented
public annotation class EolentContentLanguage

/** The `language` query parameter of a read (hub `spec/content-languages.md`): the language to answer in, apart. */
public object ContentLanguageParameter {
    public const val NAME: String = "language"

    /**
     * The asked language, or null when the request names none.
     *
     * @throws ValidationException `400 Eolent.Validation`: not one well-formed language tag.
     */
    public fun read(request: HttpServletRequest): String? {
        val values = request.getParameterValues(NAME)?.toList() ?: return null
        problem(mapOf(NAME to values))?.let { throw ValidationException(listOf(it)) }
        return values.single()
    }

    internal fun problem(parameters: Map<String, List<String>>): ValidationItem? {
        val values = parameters[NAME] ?: return null
        if (values.size == 1 && Cultures.isValidTag(values.single())) return null
        return ValidationItem(PlatformErrors.Items.INVALID, ProblemLocation.Parameter(NAME))
    }
}
