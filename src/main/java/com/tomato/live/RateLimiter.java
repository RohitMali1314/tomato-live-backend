package com.tomato.live;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;
import java.util.function.LongSupplier;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Instance-local token buckets. Keys are validated actor IDs, never untrusted
 * X-Forwarded-For or raw JWTs. Public endpoints use explicitly shared budgets.
 */
@Component
class RateLimiter {
    record Limit(int perMinute,int burst){
        Limit { if(perMinute<1||burst<1)throw new IllegalArgumentException("Rate limit must be positive"); }
    }
    private static final long MINUTE_NANOS=60_000_000_000L;
    private static final long IDLE_NANOS=10*MINUTE_NANOS;
    private static final Limit EVAL=new Limit(60,30), ADMIN=new Limit(30,10), WEBHOOK=new Limit(1200,600);
    private static final class Bucket {
        final Limit limit; double tokens; long last;
        Bucket(Limit limit,long now){this.limit=limit;tokens=limit.burst();last=now;}
        double replenished(long now){
            return Math.min(limit.burst(),tokens+Math.max(0,now-last)*(double)limit.perMinute()/MINUTE_NANOS);
        }
    }
    static final class Exceeded extends ApiException {
        final long retryAfter;
        Exceeded(long retryAfter){super(429,"RATE_LIMITED","Too many requests; retry later");this.retryAfter=retryAfter;}
    }

    private final boolean enabled;
    private final Limit general,location;
    private final LongSupplier clock;
    private final Semaphore slots;
    private final ConcurrentHashMap<String,Bucket> buckets=new ConcurrentHashMap<>();

    @Autowired
    RateLimiter(@Value("${tomato.rate-limit-enabled:true}")boolean enabled,
                @Value("${tomato.rate-general-per-minute:600}")int generalPerMinute,
                @Value("${tomato.rate-general-burst:300}")int generalBurst,
                @Value("${tomato.rate-location-per-minute:60}")int locationPerMinute,
                @Value("${tomato.rate-location-burst:10}")int locationBurst){
        this(enabled,new Limit(generalPerMinute,generalBurst),new Limit(locationPerMinute,locationBurst),System::nanoTime,50000);
    }

    RateLimiter(boolean enabled,Limit general,Limit location,LongSupplier clock,int maxBuckets){
        this.enabled=enabled;this.general=general;this.location=location;this.clock=clock;this.slots=new Semaphore(maxBuckets);
    }

    void actor(String id,boolean isLocation){
        check((isLocation?"location:":"actor:")+id,isLocation?location:general);
    }
    void publicEndpoint(String name){
        switch(name){
            case "eval" -> check("public:eval",EVAL);
            case "admin" -> check("public:admin",ADMIN);
            case "webhook" -> check("public:webhook",WEBHOOK);
            default -> throw new IllegalArgumentException("Unknown public endpoint budget");
        }
    }

    private void check(String key,Limit limit){
        if(!enabled)return;
        // compute serializes only updates to the same key; different actors can proceed in parallel.
        long[] retry={0};
        buckets.compute(key,(k,b)->{
            long now=clock.getAsLong();
            if(b==null){
                if(!slots.tryAcquire()){retry[0]=60;return null;}
                b=new Bucket(limit,now);
            }
            b.tokens=b.replenished(now); b.last=now;
            if(b.tokens>=1)b.tokens-=1;
            else retry[0]=Math.max(1,(long)Math.ceil((1-b.tokens)*60/b.limit.perMinute()));
            return b;
        });
        if(retry[0]>0)throw new Exceeded(retry[0]);
    }

    @Scheduled(fixedDelay=60000)
    void evictIdle(){
        if(!enabled)return;
        long now=clock.getAsLong();
        buckets.forEach((key,ignored)->buckets.computeIfPresent(key,(k,b)->{
            // Evict only a fully refilled idle bucket, so eviction cannot reset a partial quota.
            if(now-b.last>=IDLE_NANOS && b.replenished(now)>=b.limit.burst()){
                slots.release();return null;
            }
            return b;
        }));
    }
}
