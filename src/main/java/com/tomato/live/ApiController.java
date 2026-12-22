package com.tomato.live;

import java.util.*;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;

@RestController
class ApiController {
    final Auth auth;final ActorService actors;final OrderService orders;final DispatchService dispatch;final TrackingService tracking;final PaymentService payments;final SupportService support;final RateLimiter limiter;final RoutePlanner routes;final SurgeService surge;
    ApiController(Auth auth,ActorService actors,OrderService orders,DispatchService dispatch,TrackingService tracking,PaymentService payments,SupportService support,RateLimiter limiter,RoutePlanner routes,SurgeService surge){this.auth=auth;this.actors=actors;this.orders=orders;this.dispatch=dispatch;this.tracking=tracking;this.payments=payments;this.support=support;this.limiter=limiter;this.routes=routes;this.surge=surge;}
    @GetMapping("/") ResponseEntity<Void> root(){return ResponseEntity.status(303).location(java.net.URI.create("/demo.html")).build();}
    @GetMapping("/api/info") Map<String,Object> info(){return Map.of("service","Tomato Live","status","UP","docs","/docs","health","/health");}
    @GetMapping("/health") Map<String,Object> health(){orders.health();return Map.of("status","UP");}
    @Operation(summary="Create test actors; environment gated")
    @PostMapping("/api/eval/actors") Map<String,Object> seed(@RequestBody Map<String,Object> input){limiter.publicEndpoint("eval");return actors.seed(input);}
    @PostMapping("/api/auth/admin") Map<String,Object> admin(@RequestHeader("X-Admin-Key")String key){limiter.publicEndpoint("admin");return actors.admin(key);}
    @SecurityRequirement(name="bearerAuth")
    @PostMapping("/api/admin/actors") Map<String,Object> provision(HttpServletRequest request,@RequestBody Map<String,Object> input){auth.require(request,"ADMIN");return actors.provision(input);}
    @SecurityRequirement(name="bearerAuth")
    @Operation(summary="Create an order idempotently (customer)")
    @PostMapping("/api/orders") ResponseEntity<?> create(HttpServletRequest request,@RequestHeader("Idempotency-Key")String key,@RequestBody Map<String,Object> input){return ResponseEntity.status(201).body(orders.create(auth.require(request,"CUSTOMER"),key,input));}
    @SecurityRequirement(name="bearerAuth")
    @PostMapping("/api/orders/{id}/status") Map<String,Object> status(HttpServletRequest request,@PathVariable String id,@RequestBody Map<String,Object> input){return orders.transition(auth.require(request),id,Values.str(input,"status"));}
    @SecurityRequirement(name="bearerAuth")
    @GetMapping("/api/orders/{id}") Map<String,Object> get(HttpServletRequest request,@PathVariable String id){return orders.get(auth.require(request),id);}
    @SecurityRequirement(name="bearerAuth")
    @GetMapping(value="/api/orders/{id}/track",produces=MediaType.TEXT_EVENT_STREAM_VALUE) SseEmitter track(HttpServletRequest request,@PathVariable String id){return tracking.subscribe(auth.require(request),id);}
    @SecurityRequirement(name="bearerAuth")
    @PostMapping("/api/riders/{id}/location") Map<String,Object> location(HttpServletRequest request,@PathVariable String id,@RequestBody Map<String,Object> input){auth.rider(auth.require(request,"RIDER","ADMIN"),id);return actors.location(id,input);}
    @SecurityRequirement(name="bearerAuth")
    @GetMapping("/api/riders/{id}/offers") Map<String,Object> offers(HttpServletRequest request,@PathVariable String id){auth.rider(auth.require(request,"RIDER","ADMIN"),id);return Map.of("offers",dispatch.offers(id));}
    @SecurityRequirement(name="bearerAuth")
    @PostMapping("/api/riders/{id}/offers/{offerId}/accept") Map<String,Object> accept(HttpServletRequest request,@PathVariable String id,@PathVariable String offerId){auth.rider(auth.require(request,"RIDER","ADMIN"),id);return dispatch.accept(id,offerId);}
    @SecurityRequirement(name="bearerAuth")
    @Operation(summary="Read planned pickup and dropoff stops for assigned orders")
    @GetMapping("/api/riders/{id}/route") Map<String,Object> route(HttpServletRequest request,@PathVariable String id){
        auth.rider(auth.require(request,"RIDER","ADMIN"),id);return routes.view(id);
    }
    @SecurityRequirement(name="bearerAuth")
    @Operation(summary="Read sampled dispatch pressure in a coordinate grid cell")
    @GetMapping("/api/dispatch/surge") Map<String,Object> surge(HttpServletRequest request,@RequestParam double lat,@RequestParam double lng){
        auth.require(request,"RESTAURANT","ADMIN","RIDER");return surge.view(new Values.Point(lat,lng));
    }
    @PostMapping("/api/payments/webhook") Map<String,Object> payment(@RequestHeader("X-Signature")String signature,@RequestBody byte[] body){limiter.publicEndpoint("webhook");return payments.process(signature,body);}
    @SecurityRequirement(name="bearerAuth")
    @GetMapping("/api/admin/delays") Map<String,Object> delays(HttpServletRequest request){auth.require(request,"ADMIN");return support.ops();}
    @SecurityRequirement(name="bearerAuth")
    @PostMapping("/api/support/ask") Map<String,Object> ask(HttpServletRequest request,@RequestBody Map<String,Object> input){return support.ask(auth.require(request,"CUSTOMER","ADMIN"),input);}
}
