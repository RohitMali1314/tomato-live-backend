package com.tomato.live;

import java.util.Map;
import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.bind.MissingRequestHeaderException;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.web.servlet.resource.NoResourceFoundException;
import org.springframework.web.HttpRequestMethodNotSupportedException;

class ApiException extends RuntimeException {
    final int status;
    final String code;
    ApiException(int status,String code,String message){super(message);this.status=status;this.code=code;}
    static ApiException bad(String message){return new ApiException(400,"VALIDATION_ERROR",message);}
    static ApiException forbidden(){return new ApiException(403,"FORBIDDEN","Actor cannot access this resource");}
    static ApiException missing(String message){return new ApiException(404,"NOT_FOUND",message);}
    static ApiException conflict(String message){return new ApiException(409,"CONFLICT",message);}
}
@RestControllerAdvice
class Errors {
    static Map<String,Object> body(String code,String message){return Map.of("error",Map.of("code",code,"message",message));}
    @ExceptionHandler(ApiException.class)
    ResponseEntity<?> api(ApiException e){
        var response=ResponseEntity.status(e.status).contentType(MediaType.APPLICATION_JSON);
        if(e instanceof RateLimiter.Exceeded exceeded)response.header("Retry-After",Long.toString(exceeded.retryAfter));
        return response.body(body(e.code,e.getMessage()));
    }
    @ExceptionHandler({MissingRequestHeaderException.class,HttpMessageNotReadableException.class,IllegalArgumentException.class})
    ResponseEntity<?> bad(Exception e){return ResponseEntity.badRequest().contentType(MediaType.APPLICATION_JSON).body(body("VALIDATION_ERROR","Missing or invalid request field"));}
    @ExceptionHandler(DataIntegrityViolationException.class)
    ResponseEntity<?> conflict(Exception e){return ResponseEntity.status(409).contentType(MediaType.APPLICATION_JSON).body(body("CONFLICT","Conflicting resource or duplicate event"));}
    @ExceptionHandler(NoResourceFoundException.class)
    ResponseEntity<?> missing(Exception e){return ResponseEntity.status(404).contentType(MediaType.APPLICATION_JSON).body(body("NOT_FOUND","Endpoint not found"));}
    @ExceptionHandler(HttpRequestMethodNotSupportedException.class)
    ResponseEntity<?> method(Exception e){return ResponseEntity.status(405).contentType(MediaType.APPLICATION_JSON).body(body("METHOD_NOT_ALLOWED","Unsupported HTTP method"));}
    @ExceptionHandler(org.springframework.web.HttpMediaTypeNotAcceptableException.class)
    ResponseEntity<?> unacceptable(org.springframework.web.HttpMediaTypeNotAcceptableException e){
        return ResponseEntity.status(406).contentType(MediaType.APPLICATION_JSON).body(body("NOT_ACCEPTABLE","Requested response media type is not supported"));
    }
    @ExceptionHandler(org.springframework.web.context.request.async.AsyncRequestNotUsableException.class)
    void disconnected(org.springframework.web.context.request.async.AsyncRequestNotUsableException e,
                      jakarta.servlet.http.HttpServletResponse response){
        // The response cannot be written anymore. Do not attempt a second JSON error body.
        org.slf4j.LoggerFactory.getLogger(Errors.class).debug("Async response closed",e);
    }
    @ExceptionHandler(Exception.class)
    ResponseEntity<?> fallback(Exception e){org.slf4j.LoggerFactory.getLogger(Errors.class).error("Request failed",e);return ResponseEntity.status(500).contentType(MediaType.APPLICATION_JSON).body(body("INTERNAL_ERROR","Request could not be completed"));}
}
