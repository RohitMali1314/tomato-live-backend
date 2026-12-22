package com.tomato.live;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

class RateLimiterTest {
    @Test void refillsOverTimeAndSeparatesActorsAndBudgets(){
        var clock=new AtomicLong();
        var limiter=new RateLimiter(true,new RateLimiter.Limit(120,2),new RateLimiter.Limit(60,1),clock::get,50);
        limiter.actor("r1",true);
        assertThatThrownBy(()->limiter.actor("r1",true)).isInstanceOf(RateLimiter.Exceeded.class);
        limiter.actor("r2",true);
        limiter.actor("r1",false);limiter.actor("r1",false);
        assertThatThrownBy(()->limiter.actor("r1",false)).isInstanceOf(RateLimiter.Exceeded.class);
        clock.addAndGet(1_000_000_000L);
        limiter.actor("r1",true);limiter.actor("r1",false);
    }
    @Test void concurrentBurstNeverExceedsBucket(){
        var clock=new AtomicLong();
        var limiter=new RateLimiter(true,new RateLimiter.Limit(60,10),new RateLimiter.Limit(60,10),clock::get,50);
        try(var pool=Executors.newVirtualThreadPerTaskExecutor()){
            List<Future<Boolean>> results=new ArrayList<>();
            for(int i=0;i<50;i++)results.add(pool.submit(()->{
                try{limiter.actor("same",true);return true;}catch(RateLimiter.Exceeded e){return false;}
            }));
            int allowed=0;for(var f:results)if(f.get(5,TimeUnit.SECONDS))allowed++;
            assertThat(allowed).isEqualTo(10);
        }catch(Exception e){throw new AssertionError(e);}
    }
    @Test void boundedStorageAndIdleEviction(){
        var clock=new AtomicLong();
        var limiter=new RateLimiter(true,new RateLimiter.Limit(60,10),new RateLimiter.Limit(60,10),clock::get,1);
        limiter.actor("r1",true);
        assertThatThrownBy(()->limiter.actor("r2",true)).isInstanceOf(RateLimiter.Exceeded.class);
        clock.addAndGet(601_000_000_000L);
        limiter.evictIdle();
        limiter.actor("r2",true);
    }
}
