package com.rag.app.exceptions;

import com.rag.app.dto.ApiError;
import com.rag.app.dto.ErrorResponse;
import com.rag.app.model.RagModels;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.authentication.DisabledException;
import org.springframework.security.core.AuthenticationException;
import org.springframework.security.core.userdetails.UsernameNotFoundException;
import org.springframework.validation.FieldError;
import org.springframework.web.context.request.async.AsyncRequestTimeoutException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.multipart.MaxUploadSizeExceededException;

import javax.security.auth.login.CredentialExpiredException;
import java.io.IOException;
import java.util.stream.Collectors;

@Slf4j
@RestControllerAdvice
public class GlobalExceptionHandler {

    @ExceptionHandler(ResourceNotFoundException.class)
    public ResponseEntity<ErrorResponse> handleResourceNotFoundException(ResourceNotFoundException exception) {
        ErrorResponse internalServerError = new ErrorResponse(exception.getMessage(), HttpStatus.NOT_FOUND);
        return ResponseEntity.status(HttpStatus.NOT_FOUND).body(internalServerError);
    }

    @ExceptionHandler(BadRequestException.class)
    public ResponseEntity<ErrorResponse> handleBadRequestException(BadRequestException exception) {
        ErrorResponse internalServerError = new ErrorResponse(exception.getMessage(), HttpStatus.BAD_REQUEST);
        return ResponseEntity.status(HttpStatus.BAD_REQUEST).body(internalServerError);
    }

    @ExceptionHandler({
            UsernameNotFoundException.class,
            CredentialExpiredException.class,
            AuthenticationException.class,
            DisabledException.class
    })
    public ResponseEntity<ApiError> handleAuthException(Exception e, HttpServletRequest request) {
        var apiError = ApiError.of(HttpStatus.BAD_REQUEST.value(),"Bad Request",e.getMessage(),request.getRequestURI());
        return ResponseEntity.badRequest().body(apiError);
    }

    @ExceptionHandler(MethodArgumentNotValidException.class)
    public ResponseEntity<RagModels.ErrorResponse> handleValidation(MethodArgumentNotValidException ex) {
        String details = ex.getBindingResult().getFieldErrors().stream()
                .map(FieldError::getDefaultMessage)
                .collect(Collectors.joining(", "));
        return ResponseEntity.badRequest()
                .body(new RagModels.ErrorResponse("Validation failed", details, 400));
    }

    @ExceptionHandler(MaxUploadSizeExceededException.class)
    public ResponseEntity<RagModels.ErrorResponse> handleMaxSize(MaxUploadSizeExceededException ex) {
        return ResponseEntity.status(HttpStatus.PAYLOAD_TOO_LARGE)
                .body(new RagModels.ErrorResponse("File too large",
                        "Maximum upload size is 50 MB. Please upload a smaller PDF.", 413));
    }

    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseEntity<RagModels.ErrorResponse> handleIllegalArg(IllegalArgumentException ex) {
        return ResponseEntity.badRequest()
                .body(new RagModels.ErrorResponse("Invalid request", ex.getMessage(), 400));
    }

    @ExceptionHandler(AsyncRequestTimeoutException.class)
    public void handleAsyncTimeout(AsyncRequestTimeoutException ex,
                                   HttpServletResponse response) throws IOException {
        log.warn("Async request timed out");
        if (response.isCommitted()) return;

        response.resetBuffer();
        response.setStatus(HttpStatus.SERVICE_UNAVAILABLE.value());
        response.setContentType(MediaType.TEXT_PLAIN_VALUE);
        response.getWriter().write("The answer is taking too long. Please try a shorter question or try again.");
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<?> handleGeneral(Exception ex,
                                           HttpServletRequest request,
                                           HttpServletResponse response) {
        log.error("Unhandled exception", ex);
        if (response.isCommitted()) {
            log.warn("Response already committed; skipping JSON error body");
            return null;
        }

        String contentType = response.getContentType();
        String accept = request.getHeader("Accept");
        boolean eventStream = (contentType != null && contentType.contains(MediaType.TEXT_EVENT_STREAM_VALUE))
                || (accept != null && accept.contains(MediaType.TEXT_EVENT_STREAM_VALUE));
        if (eventStream) {
            response.resetBuffer();
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                    .contentType(MediaType.TEXT_PLAIN)
                    .body("The answer stream failed. Please try again.");
        }

        // Give a friendlier message when Ollama is simply not running
        if (ex.getMessage() != null && ex.getMessage().contains("Connection refused")) {
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                    .body(new RagModels.ErrorResponse("Ollama not reachable",
                            "Make sure Ollama is running: `ollama serve`", 503));
        }

        return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                .body(new RagModels.ErrorResponse("Internal server error",
                        "An unexpected error occurred. Please try again.", 500));
    }
}
