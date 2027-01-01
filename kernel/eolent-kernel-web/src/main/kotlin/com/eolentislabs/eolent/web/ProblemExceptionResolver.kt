package com.eolentislabs.eolent.web

import com.eolentislabs.eolent.kernel.audit.AuditOperation
import com.eolentislabs.eolent.kernel.audit.DeniedAttempt
import com.eolentislabs.eolent.kernel.audit.DeniedAuditRecorder
import com.eolentislabs.eolent.kernel.errors.EolentException
import com.eolentislabs.eolent.kernel.errors.PermissionNotHeldException
import com.eolentislabs.eolent.kernel.errors.PlatformErrors
import com.eolentislabs.eolent.kernel.errors.ProblemLocation
import com.eolentislabs.eolent.kernel.errors.ValidationItem
import com.eolentislabs.eolent.kernel.idempotency.IdempotencyConflictException
import com.eolentislabs.eolent.kernel.persistence.UniqueRule
import com.eolentislabs.eolent.kernel.persistence.UniqueRules
import com.eolentislabs.eolent.kernel.persistence.UniqueViolationException
import com.eolentislabs.eolent.kernel.tenancy.TenantContext
import com.eolentislabs.eolent.kernel.tenancy.TenantRequiredException
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.springframework.core.annotation.AnnotatedElementUtils
import org.springframework.http.ResponseEntity
import org.springframework.http.converter.HttpMessageNotReadableException
import org.springframework.web.ErrorResponse
import org.springframework.web.HttpMediaTypeNotAcceptableException
import org.springframework.web.HttpMediaTypeNotSupportedException
import org.springframework.web.HttpRequestMethodNotSupportedException
import org.springframework.web.bind.MissingRequestHeaderException
import org.springframework.web.bind.MissingServletRequestParameterException
import org.springframework.web.bind.annotation.ResponseStatus
import org.springframework.web.method.HandlerMethod
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException
import org.springframework.web.multipart.MaxUploadSizeExceededException
import org.springframework.web.servlet.HandlerExceptionResolver
import org.springframework.web.servlet.ModelAndView
import org.springframework.web.servlet.NoHandlerFoundException
import org.springframework.web.servlet.resource.NoResourceFoundException
import tools.jackson.databind.DatabindException
import java.lang.reflect.ParameterizedType
import java.lang.reflect.Type

/**
 * Turns every exception that reaches Spring MVC into a problem details response (hub `spec/error-format.md`): Eolent's
 * own exceptions with their code, the framework's with the platform code of their status, and anything else as
 * `500 Eolent.Internal` with nothing of the exception in the body. It runs after the application's `@ExceptionHandler`
 * methods, which keep the exceptions they handle, and before Spring's other resolvers.
 */
public class ProblemExceptionResolver(
    private val writer: ProblemWriter,
    /** Records a grant that asked for more than the caller holds (spec/audit.md section 1); absent without an audit stack. */
    private val denied: () -> DeniedAuditRecorder? = { null },
    /** What the data layer knows of unique violations and their rules; absent without a data layer. */
    private val unique: () -> UniqueRules? = { null },
) : HandlerExceptionResolver {
    private val logger: System.Logger = System.getLogger(ProblemExceptionResolver::class.java.name)

    override fun resolveException(
        request: HttpServletRequest,
        response: HttpServletResponse,
        handler: Any?,
        exception: Exception,
    ): ModelAndView? {
        // The idempotency filter answers a lost race for a key from the winner; the exception has to reach it.
        if (exception is IdempotencyConflictException) return null
        // Eolent's own exceptions already say what they are; a save outside the unit of work is read here.
        val violation = exception as? UniqueViolationException ?: if (exception is EolentException) null else unique()?.read(exception)
        val rule = violation?.let { unique()?.ruleOf(it) }
        val problem = if (violation != null) duplicate(rule, handler) else problemOf(exception)
        if (problem.type.status >= SERVER_ERROR) {
            // The operation or the handler, not the path: a path can carry identifiers that do not belong in a log.
            val where = AuditOperation.current ?: handler?.toString() ?: "no handler"
            val failed = "${request.method} $where failed with ${problem.type.code}"
            if (violation == null) {
                logger.log(System.Logger.Level.ERROR, failed, exception)
            } else {
                // Without the exception: the database's message holds the values that the caller sent.
                logger.log(
                    System.Logger.Level.ERROR,
                    "$failed: the unique rule ${violation.constraintName} of ${violation.tableName} does not include the tenant",
                )
            }
        }
        writer.write(request, response, problem)
        if (exception is PermissionNotHeldException) recordEscalation(request)
        return ModelAndView()
    }

    // A unique rule that no code of the module answered for (spec/error-format.md section 4a). Properties are named only
    // when all of them are in what the operation answers, and nothing of the database's own names or values ever is.
    private fun duplicate(
        rule: UniqueRule?,
        handler: Any?,
    ): Problem {
        // A fault only where the rule is known to leave the tenant out. Of a rule that is not known the specification says:
        // "where it does not know the rule, it answers Eolent.Duplicate without properties"; that a unique rule of tenant
        // data holds the tenant is the duty of the module that writes it.
        if (rule?.acrossTenants == true) return Problem(PlatformErrors.INTERNAL)
        val properties = rule?.properties ?: return Problem(PlatformErrors.DUPLICATE)
        val answered = answeredType(handler)?.let(writer::propertiesOf).orEmpty()
        if (!answered.containsAll(properties)) return Problem(PlatformErrors.DUPLICATE)
        return Problem(PlatformErrors.DUPLICATE, mapOf("properties" to properties))
    }

    // What the handler answers: its declared return type, without the ResponseEntity around it.
    private fun answeredType(handler: Any?): Type? {
        val method = (handler as? HandlerMethod)?.method ?: return null
        val type = method.genericReturnType
        if (type is ParameterizedType && type.rawType == ResponseEntity::class.java) return type.actualTypeArguments.single()
        return type.takeUnless { it == Void.TYPE || it == ResponseEntity::class.java }
    }

    private fun problemOf(exception: Exception): Problem =
        when (exception) {
            is EolentException -> Problem.of(exception)
            is TenantRequiredException -> Problem(PlatformErrors.TENANT_REQUIRED)
            is NoHandlerFoundException, is NoResourceFoundException -> Problem(PlatformErrors.NOT_FOUND)
            is HttpRequestMethodNotSupportedException -> methodNotAllowed(exception)
            is HttpMediaTypeNotAcceptableException -> Problem(PlatformErrors.NOT_ACCEPTABLE)
            is HttpMediaTypeNotSupportedException -> Problem(PlatformErrors.UNSUPPORTED_MEDIA_TYPE)
            is MaxUploadSizeExceededException -> Problem(PlatformErrors.PAYLOAD_TOO_LARGE)
            else -> inputProblem(exception) ?: frameworkProblem(exception)
        }

    // A request whose body or parameters cannot be read: 400 Eolent.Validation with an item that says where.
    private fun inputProblem(exception: Exception): Problem? =
        when (exception) {
            is HttpMessageNotReadableException -> unreadableBody(exception)

            is MissingServletRequestParameterException -> parameter(PlatformErrors.Items.REQUIRED, exception.parameterName)

            // spec/error-format.md section 4: `parameter` names "the offending query parameter or header".
            is MissingRequestHeaderException -> parameter(PlatformErrors.Items.REQUIRED, exception.headerName)

            is MethodArgumentTypeMismatchException -> parameter(PlatformErrors.Items.INVALID, exception.name)

            else -> null
        }

    // A value of the body that cannot be read as its type is invalid, at its own place; a body that cannot be parsed is
    // malformed.
    private fun unreadableBody(exception: HttpMessageNotReadableException): Problem {
        val path = (exception.cause as? DatabindException)?.path.orEmpty()
        if (path.isEmpty()) return Problem.validation(ValidationItem(PlatformErrors.Items.MALFORMED))
        val pointer =
            path.joinToString("") { step ->
                "/" + (step.propertyName?.replace("~", "~0")?.replace("/", "~1") ?: step.index.toString())
            }
        return Problem.validation(ValidationItem(PlatformErrors.Items.INVALID, ProblemLocation.Pointer(pointer)))
    }

    private fun frameworkProblem(exception: Exception): Problem =
        when (exception) {
            is ErrorResponse -> Problem.forStatus(exception.statusCode.value())
            else -> declaredStatus(exception)?.let(Problem::forStatus) ?: Problem(PlatformErrors.INTERNAL)
        }

    // An attempt at privilege escalation is audited like a refused permission: best effort, off the request's thread.
    private fun recordEscalation(request: HttpServletRequest) {
        val caller = TenantContext.currentCaller ?: return
        val recorder = denied() ?: return
        val attempt = DeniedAttempt(caller, TenantContext.currentTenantId, AuditOperation.current, request.method, request.requestURI)
        RequestTrace.inBackground(request) { recorder.record(attempt) }
    }

    // An exception class annotated with @ResponseStatus answers with that status and its platform code.
    private fun declaredStatus(exception: Exception): Int? =
        AnnotatedElementUtils
            .findMergedAnnotation(exception.javaClass, ResponseStatus::class.java)
            ?.code
            ?.value()
            ?.takeIf { it >= CLIENT_ERROR }

    private fun methodNotAllowed(exception: HttpRequestMethodNotSupportedException): Problem {
        val allowed = exception.supportedHttpMethods.orEmpty().joinToString(", ") { it.name() }
        return Problem(PlatformErrors.METHOD_NOT_ALLOWED, headers = mapOf("Allow" to allowed))
    }

    private fun parameter(
        code: com.eolentislabs.eolent.kernel.errors.ErrorCode,
        name: String,
    ): Problem = Problem.validation(ValidationItem(code, ProblemLocation.Parameter(name)))

    private companion object {
        const val CLIENT_ERROR = 400
        const val SERVER_ERROR = 500
    }
}
