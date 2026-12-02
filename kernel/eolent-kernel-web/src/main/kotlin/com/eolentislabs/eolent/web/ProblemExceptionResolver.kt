package com.eolentislabs.eolent.web

import com.eolentislabs.eolent.kernel.errors.EolentException
import com.eolentislabs.eolent.kernel.errors.PlatformErrors
import com.eolentislabs.eolent.kernel.errors.ProblemLocation
import com.eolentislabs.eolent.kernel.errors.ValidationItem
import com.eolentislabs.eolent.kernel.tenancy.TenantRequiredException
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.springframework.core.Ordered
import org.springframework.http.converter.HttpMessageNotReadableException
import org.springframework.web.ErrorResponse
import org.springframework.web.HttpMediaTypeNotAcceptableException
import org.springframework.web.HttpMediaTypeNotSupportedException
import org.springframework.web.HttpRequestMethodNotSupportedException
import org.springframework.web.bind.MissingRequestHeaderException
import org.springframework.web.bind.MissingServletRequestParameterException
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException
import org.springframework.web.multipart.MaxUploadSizeExceededException
import org.springframework.web.servlet.HandlerExceptionResolver
import org.springframework.web.servlet.ModelAndView
import org.springframework.web.servlet.NoHandlerFoundException
import org.springframework.web.servlet.resource.NoResourceFoundException

/**
 * Turns every exception that reaches Spring MVC into a problem details response (hub `spec/error-format.md`): Eolent's
 * own exceptions with their code, the framework's with the platform code of their status, and anything else as
 * `500 Eolent.Internal` with nothing of the exception in the body. It runs before Spring's own resolvers.
 */
public class ProblemExceptionResolver(
    private val writer: ProblemWriter,
) : HandlerExceptionResolver,
    Ordered {
    private val logger: System.Logger = System.getLogger(ProblemExceptionResolver::class.java.name)

    override fun getOrder(): Int = Ordered.HIGHEST_PRECEDENCE

    override fun resolveException(
        request: HttpServletRequest,
        response: HttpServletResponse,
        handler: Any?,
        exception: Exception,
    ): ModelAndView {
        val problem = problemOf(exception)
        if (problem.type.status >= SERVER_ERROR) {
            logger.log(System.Logger.Level.ERROR, "${request.method} ${request.requestURI} failed with ${problem.type.code}", exception)
        }
        writer.write(request, response, problem)
        return ModelAndView()
    }

    private fun problemOf(exception: Exception): Problem =
        when (exception) {
            is EolentException -> Problem.of(exception)
            is TenantRequiredException -> Problem(PlatformErrors.TENANT_REQUIRED)
            is NoHandlerFoundException, is NoResourceFoundException -> Problem(PlatformErrors.NOT_FOUND)
            is HttpRequestMethodNotSupportedException -> methodNotAllowed(exception)
            is HttpMediaTypeNotAcceptableException -> Problem(PlatformErrors.NOT_ACCEPTABLE)
            is HttpMediaTypeNotSupportedException -> Problem(PlatformErrors.UNSUPPORTED_MEDIA_TYPE)
            is HttpMessageNotReadableException -> Problem.validation(ValidationItem(PlatformErrors.Items.MALFORMED))
            is MissingServletRequestParameterException -> parameter(PlatformErrors.Items.REQUIRED, exception.parameterName)
            is MissingRequestHeaderException -> parameter(PlatformErrors.Items.REQUIRED, exception.headerName)
            is MethodArgumentTypeMismatchException -> parameter(PlatformErrors.Items.INVALID, exception.name)
            is MaxUploadSizeExceededException -> Problem(PlatformErrors.PAYLOAD_TOO_LARGE)
            is ErrorResponse -> Problem.forStatus(exception.statusCode.value())
            else -> Problem(PlatformErrors.INTERNAL)
        }

    private fun methodNotAllowed(exception: HttpRequestMethodNotSupportedException): Problem {
        val allowed = exception.supportedHttpMethods.orEmpty().joinToString(", ") { it.name() }
        return Problem(PlatformErrors.METHOD_NOT_ALLOWED, headers = mapOf("Allow" to allowed))
    }

    private fun parameter(
        code: com.eolentislabs.eolent.kernel.errors.ErrorCode,
        name: String,
    ): Problem = Problem.validation(ValidationItem(code, ProblemLocation.Parameter(name)))

    private companion object {
        const val SERVER_ERROR = 500
    }
}
