package com.stocks.agent.api;

import com.stocks.agent.core.Brain;
import com.stocks.agent.core.Runs;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.client.RestClientException;

/** Problem details (RFC 9457), like every service. `detail` is written for people. */
@RestControllerAdvice
class ApiExceptionHandler {

    @ExceptionHandler(Brain.NoModel.class)
    ProblemDetail noModel(Brain.NoModel e) {
        return ProblemDetail.forStatusAndDetail(HttpStatus.SERVICE_UNAVAILABLE, e.getMessage() + ".");
    }

    @ExceptionHandler(Runs.Over.class)
    ProblemDetail over(Runs.Over e) {
        return ProblemDetail.forStatusAndDetail(HttpStatus.TOO_MANY_REQUESTS, e.getMessage());
    }

    @ExceptionHandler(Runs.Busy.class)
    ProblemDetail busy(Runs.Busy e) {
        return ProblemDetail.forStatusAndDetail(HttpStatus.CONFLICT, e.getMessage());
    }

    @ExceptionHandler(AgentController.NotFound.class)
    ProblemDetail notFound() {
        return ProblemDetail.forStatusAndDetail(HttpStatus.NOT_FOUND, "There is no such run. Runs are forgotten when agent-service restarts.");
    }

    @ExceptionHandler(IllegalArgumentException.class)
    ProblemDetail bad(IllegalArgumentException e) {
        return ProblemDetail.forStatusAndDetail(HttpStatus.BAD_REQUEST, capital(e.getMessage()) + ".");
    }

    @ExceptionHandler(IllegalStateException.class)
    ProblemDetail state(IllegalStateException e) {
        return ProblemDetail.forStatusAndDetail(HttpStatus.CONFLICT, capital(e.getMessage()) + ".");
    }

    @ExceptionHandler(RestClientException.class)
    ProblemDetail otherServiceDown(RestClientException e) {
        return ProblemDetail.forStatusAndDetail(HttpStatus.SERVICE_UNAVAILABLE, "Part of the exchange doesn't answer. Try again in a moment.");
    }

    /** Cassandra is down or slow. The profile can't be read or kept, so say that rather than show a half-checked one. */
    @ExceptionHandler(com.datastax.oss.driver.api.core.DriverException.class)
    ProblemDetail store() {
        return ProblemDetail.forStatusAndDetail(HttpStatus.SERVICE_UNAVAILABLE, "Your skills are kept in Cassandra, which doesn't answer. Start it with ./dev.sh up, then try again.");
    }

    private static String capital(String s) {
        return s == null || s.isEmpty() ? "Bad request" : Character.toUpperCase(s.charAt(0)) + s.substring(1);
    }
}
