package com.tomato.live;

import java.io.IOException;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import static org.assertj.core.api.Assertions.assertThat;

class TrackingServiceTest {
    @Test void disconnectedStreamIsRemovedWithoutSecondWrite() {
        TrackingService tracking=new TrackingService(null,null);
        SseEmitter broken=new SseEmitter(){
            @Override public void send(SseEventBuilder event)throws IOException {
                throw new IOException("client disconnected");
            }
            @Override public synchronized void complete(){
                throw new AssertionError("must not flush a broken response");
            }
        };
        var subscription=new TrackingService.Subscription("order",broken,new AtomicReference<>());
        tracking.subscriptions.put("stream",subscription);
        tracking.send("stream",subscription,Map.of("status","READY"),true);
        assertThat(tracking.subscriptions).isEmpty();
    }
}
