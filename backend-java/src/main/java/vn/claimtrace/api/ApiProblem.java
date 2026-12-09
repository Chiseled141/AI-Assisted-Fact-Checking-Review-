package vn.claimtrace.api;

import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

record ErrorBody(Object detail) {}

public final class ApiProblem extends RuntimeException {
    private final HttpStatus status;
    private final Object detail;

    public ApiProblem(HttpStatus status, Object detail) {
        this.status = status;
        this.detail = detail;
    }

    public static ApiProblem unauthorized() {
        return new ApiProblem(HttpStatus.UNAUTHORIZED, "Log in to continue.");
    }

    public static ApiProblem notFound() {
        return new ApiProblem(HttpStatus.NOT_FOUND, "Not found.");
    }

    @RestControllerAdvice
    public static class Handler {
        @ExceptionHandler(ApiProblem.class)
        ResponseEntity<ErrorBody> problem(ApiProblem problem) {
            return ResponseEntity.status(problem.status).body(new ErrorBody(problem.detail));
        }
    }
}
