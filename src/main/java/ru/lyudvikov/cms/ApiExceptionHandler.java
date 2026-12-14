package ru.lyudvikov.cms;

import org.springframework.web.bind.annotation.*;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.http.*;
import org.springframework.web.server.ResponseStatusException;

@RestControllerAdvice
public class ApiExceptionHandler {
    @ExceptionHandler(ResponseStatusException.class)
    public ProblemDetail status(ResponseStatusException ex){return ProblemDetail.forStatusAndDetail(ex.getStatusCode(),ex.getReason()==null?"Request failed":ex.getReason());}
    @ExceptionHandler(MethodArgumentNotValidException.class)
    public ProblemDetail validation(MethodArgumentNotValidException ex){
        var detail=ProblemDetail.forStatusAndDetail(HttpStatus.BAD_REQUEST,"Validation failed");
        detail.setProperty("errors",ex.getBindingResult().getFieldErrors().stream().map(e->e.getField()+": "+e.getDefaultMessage()).toList());
        return detail;
    }
    @ExceptionHandler({HttpMessageNotReadableException.class,MethodArgumentTypeMismatchException.class})
    public ProblemDetail malformed(Exception ex){return ProblemDetail.forStatusAndDetail(HttpStatus.BAD_REQUEST,"Malformed JSON or invalid parameter value");}
    @ExceptionHandler(DataIntegrityViolationException.class)
    public ProblemDetail conflict(DataIntegrityViolationException ex){return ProblemDetail.forStatusAndDetail(HttpStatus.CONFLICT,"A record with these unique values already exists");}
    @ExceptionHandler(OptimisticLockingFailureException.class)
    public ProblemDetail concurrentUpdate(OptimisticLockingFailureException ex){return ProblemDetail.forStatusAndDetail(HttpStatus.CONFLICT,"Content was modified concurrently; reload and retry");}
    @ExceptionHandler({org.springframework.data.redis.RedisConnectionFailureException.class,
        org.springframework.dao.QueryTimeoutException.class,
        org.springframework.data.redis.RedisSystemException.class})
    public ProblemDetail redisUnavailable(Exception ex){return ProblemDetail.forStatusAndDetail(HttpStatus.SERVICE_UNAVAILABLE,"Redis is temporarily unavailable");}
}
