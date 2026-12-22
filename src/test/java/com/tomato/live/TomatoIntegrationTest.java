package com.tomato.live;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;
import java.util.*;
import java.util.concurrent.*;
import java.nio.charset.StandardCharsets;
import com.fasterxml.jackson.databind.*;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.jdbc.core.JdbcTemplate;

@SpringBootTest(properties={"spring.datasource.url=${TEST_JDBC_URL:jdbc:h2:mem:tomato;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1}","spring.datasource.username=${TEST_DB_USER:sa}","spring.datasource.password=${TEST_DB_PASSWORD:}","tomato.eval-enabled=true","tomato.webhook-secret=integration-only-secret","tomato.jwt-secret=integration-only-jwt-secret-123456789","tomato.rate-location-per-minute=1","tomato.rate-location-burst=3"})
@AutoConfigureMockMvc
class TomatoIntegrationTest {
    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;
    @Autowired JdbcTemplate db;
    @Autowired DispatchService dispatch;
    @Autowired SurgeService surge;
    JsonNode seed(int riders,int customers,int capacity) throws Exception {
        return parse(mvc.perform(post("/api/eval/actors").contentType("application/json").content(json.writeValueAsString(Map.of("riders",riders,"restaurants",1,"customers",customers,"rider_capacity",capacity,"near",Map.of("lat",19.076,"lng",72.8777))))).andExpect(status().isOk()).andReturn());
    }
    JsonNode parse(MvcResult r)throws Exception{return json.readTree(r.getResponse().getContentAsString());}
    String tok(JsonNode j){return "Bearer "+j.get("token").asText();}
    String id(JsonNode j){return j.get("id").asText();}
    String createBody(JsonNode a)throws Exception{return json.writeValueAsString(Map.of("restaurant_id",id(a.get("restaurants").get(0)),"total",250,"dropoff",Map.of("lat",19.079,"lng",72.88)));}
    MvcResult create(JsonNode a,String key)throws Exception{return mvc.perform(post("/api/orders").header("Authorization",tok(a.get("customers").get(0))).header("Idempotency-Key",key).contentType("application/json").content(createBody(a))).andReturn();}
    String signature(String raw){long t=Values.now()/1000;return "t="+t+",v1="+HexFormat.of().formatHex(Values.hmac("integration-only-secret",(t+"."+raw).getBytes(StandardCharsets.UTF_8)));}
    String paymentBody(String id)throws Exception{return json.writeValueAsString(Map.of("id",Values.id(),"type","payment.succeeded","data",Map.of("order_id",id,"amount",250)));}
    void pay(String order)throws Exception{String raw=paymentBody(order);mvc.perform(post("/api/payments/webhook").header("X-Signature",signature(raw)).contentType("application/json").content(raw)).andExpect(status().isOk());}
    void transition(JsonNode actor,String id,String state,int expected)throws Exception{mvc.perform(post("/api/orders/"+id+"/status").header("Authorization",tok(actor)).contentType("application/json").content(json.writeValueAsString(Map.of("status",state)))).andExpect(status().is(expected));}
    String ready(JsonNode a)throws Exception{String id=id(parse(create(a,Values.id())));pay(id);var restaurant=a.get("restaurants").get(0);transition(restaurant,id,"ACCEPTED",200);transition(restaurant,id,"READY",200);return id;}
    JsonNode waitOffer(JsonNode rider,String order)throws Exception{
        long end=System.currentTimeMillis()+6000;
        while(System.currentTimeMillis()<end){
            JsonNode offers=parse(mvc.perform(get("/api/riders/"+id(rider)+"/offers").header("Authorization",tok(rider))).andExpect(status().isOk()).andReturn()).get("offers");
            for(JsonNode offer:offers)if(offer.get("order_id").asText().equals(order))return offer;
            Thread.sleep(100);
        }throw new AssertionError("No offer for "+order);
    }
    @BeforeEach void clean(){
        db.update("DELETE FROM dispatch_jobs");db.update("DELETE FROM offers");db.update("DELETE FROM payment_events");db.update("DELETE FROM orders");db.update("DELETE FROM rider_locations");db.update("DELETE FROM actors");
    }
    @Test void statePaymentAuthAndIdempotency()throws Exception{
        var a=seed(1,2,1);var customer=a.get("customers").get(0);var other=a.get("customers").get(1);var restaurant=a.get("restaurants").get(0);
        String order=id(parse(create(a,"same")));assertThat(id(parse(create(a,"same")))).isEqualTo(order);
        mvc.perform(get("/api/orders/"+order)).andExpect(status().isUnauthorized());
        mvc.perform(get("/api/orders/"+order).header("Authorization",tok(other))).andExpect(status().isForbidden());
        transition(restaurant,order,"ACCEPTED",409);
        String raw=paymentBody(order);
        mvc.perform(post("/api/payments/webhook").header("X-Signature","t=0,v1=0000").contentType("application/json").content(raw)).andExpect(status().isUnauthorized());
        mvc.perform(post("/api/payments/webhook").header("X-Signature",signature(raw)).contentType("application/json").content(raw)).andExpect(status().isOk());
        mvc.perform(post("/api/payments/webhook").header("X-Signature",signature(raw)).contentType("application/json").content(raw)).andExpect(status().isConflict());
        transition(restaurant,order,"READY",409);transition(restaurant,order,"ACCEPTED",200);transition(restaurant,order,"READY",200);
        var rider=a.get("riders").get(0);var offer=waitOffer(rider,order);
        mvc.perform(post("/api/riders/"+id(rider)+"/offers/"+offer.get("offer_id").asText()+"/accept").header("Authorization",tok(rider))).andExpect(status().isOk());
        transition(rider,order,"PICKED_UP",200);transition(rider,order,"DELIVERED",200);
        assertThat(db.queryForObject("SELECT load_count FROM actors WHERE id=?",Integer.class,id(rider))).isZero();
        mvc.perform(post("/api/support/ask").header("Authorization",tok(customer)).contentType("application/json").content(json.writeValueAsString(Map.of("order_id",order,"question","Where is my order?")))).andExpect(status().isOk()).andExpect(jsonPath("$.order.status").value("DELIVERED"));
    }
    @Test void demoPageAndPaymentOwnership()throws Exception{
        mvc.perform(get("/")).andExpect(status().isSeeOther()).andExpect(redirectedUrl("/demo.html"));
        mvc.perform(get("/demo.html")).andExpect(status().isOk());
        mvc.perform(get("/api/demo/config")).andExpect(status().isOk()).andExpect(jsonPath("$.enabled").value(true));
        var actors=seed(1,2,2);var owner=actors.get("customers").get(0);var other=actors.get("customers").get(1);
        String order=id(parse(create(actors,Values.id())));
        String url="/api/eval/orders/"+order+"/mock-payment";
        mvc.perform(post(url)).andExpect(status().isUnauthorized());
        mvc.perform(post(url).header("Authorization",tok(other))).andExpect(status().isForbidden());
        mvc.perform(post(url).header("Authorization",tok(owner))).andExpect(status().isOk()).andExpect(jsonPath("$.paid").value(true));
        mvc.perform(post(url).header("Authorization",tok(owner))).andExpect(status().isOk()).andExpect(jsonPath("$.already_paid").value(true));
        assertThat(db.queryForObject("SELECT COUNT(*) FROM payment_events WHERE order_id=?",Integer.class,order)).isEqualTo(1);
        transition(actors.get("restaurants").get(0),order,"ACCEPTED",200);
    }
    @Test void locationRateLimitReturns429AndIsolatesRiders()throws Exception{
        var a=seed(2,1,2);var rider=a.get("riders").get(0);var other=a.get("riders").get(1);
        String path="/api/riders/"+id(rider)+"/location";
        String body="{\"lat\":19.076,\"lng\":72.8777}";
        for(int i=0;i<3;i++)mvc.perform(post(path).header("Authorization",tok(rider)).contentType("application/json").content(body)).andExpect(status().isOk());
        mvc.perform(post(path).header("Authorization",tok(rider)).contentType("application/json").content(body))
            .andExpect(status().isTooManyRequests()).andExpect(header().exists("Retry-After")).andExpect(jsonPath("$.error.code").value("RATE_LIMITED"));
        mvc.perform(post("/api/riders/"+id(other)+"/location").header("Authorization",tok(other)).contentType("application/json").content(body)).andExpect(status().isOk());
    }
    @Test void compatibleRoutePreferenceAndSurgeSnapshot()throws Exception{
        var a=seed(2,1,2);var rider=a.get("riders").get(0);var other=a.get("riders").get(1);
        String first=ready(a);var offer=waitOffer(rider,first);
        mvc.perform(post("/api/riders/"+id(rider)+"/offers/"+offer.get("offer_id").asText()+"/accept").header("Authorization",tok(rider))).andExpect(status().isOk());
        // An idle rider is slightly closer. The bounded compatibility bonus favors the existing READY order's rider.
        db.update("UPDATE rider_locations SET lat=?,lng=? WHERE rider_id=?",19.077,72.8777,id(rider));
        String second=ready(a);var match=waitOffer(rider,second);
        mvc.perform(post("/api/riders/"+id(rider)+"/offers/"+match.get("offer_id").asText()+"/accept").header("Authorization",tok(rider))).andExpect(status().isOk());
        mvc.perform(get("/api/riders/"+id(rider)+"/route").header("Authorization",tok(other))).andExpect(status().isForbidden());
        var route=parse(mvc.perform(get("/api/riders/"+id(rider)+"/route").header("Authorization",tok(rider)))
            .andExpect(status().isOk()).andExpect(jsonPath("$.batched").value(true)).andExpect(jsonPath("$.active_orders").value(2))
            .andExpect(jsonPath("$.stops.length()").value(4)).andReturn());
        assertThat(route.get("stops").get(0).get("type").asText()).isEqualTo("PICKUP");
        assertThat(route.get("stops").get(1).get("type").asText()).isEqualTo("PICKUP");
        var extra=new ArrayList<String>();for(int i=0;i<6;i++)extra.add(ready(a));
        surge.refresh();
        mvc.perform(get("/api/dispatch/surge").param("lat","19.076").param("lng","72.8777").header("Authorization",tok(a.get("restaurants").get(0))))
            .andExpect(status().isOk()).andExpect(jsonPath("$.tier").value("SURGE")).andExpect(jsonPath("$.priority_boost_ms").value(3000));
        for(String order:extra)transition(a.get("customers").get(0),order,"CANCELLED",200);
        transition(rider,first,"PICKED_UP",200);transition(rider,second,"PICKED_UP",200);
        transition(rider,first,"DELIVERED",200);transition(rider,second,"DELIVERED",200);
        assertThat(db.queryForObject("SELECT load_count FROM actors WHERE id=?",Integer.class,id(rider))).isZero();
    }
    @Test void healthAndTracking()throws Exception{
        mvc.perform(get("/health")).andExpect(status().isOk()).andExpect(jsonPath("$.status").value("UP"));
        var a=seed(1,1,1);var customer=a.get("customers").get(0);var rider=a.get("riders").get(0);
        String order=ready(a);var offer=waitOffer(rider,order);
        mvc.perform(post("/api/riders/"+id(rider)+"/offers/"+offer.get("offer_id").asText()+"/accept").header("Authorization",tok(rider))).andExpect(status().isOk());
        mvc.perform(post("/api/riders/"+id(rider)+"/location").header("Authorization",tok(rider)).contentType("application/json").content("{\"lat\":19.077,\"lng\":72.879}")).andExpect(status().isOk());
        var stream=mvc.perform(get("/api/orders/"+order+"/track").header("Authorization",tok(customer))).andExpect(request().asyncStarted()).andReturn();
        assertThat(stream.getResponse().getContentAsString()).contains("event:tracking","eta_seconds","19.077");
        stream.getRequest().getAsyncContext().complete();
    }
    @Test void offerCacheInvalidatesOnCreationAndCancellation()throws Exception{
        var a=seed(1,1,1);var rider=a.get("riders").get(0);var customer=a.get("customers").get(0);
        // Prime the empty read cache; a successful assignment must invalidate it.
        mvc.perform(get("/api/riders/"+id(rider)+"/offers").header("Authorization",tok(rider)))
            .andExpect(status().isOk()).andExpect(jsonPath("$.offers.length()").value(0));
        String order=ready(a);waitOffer(rider,order);
        transition(customer,order,"CANCELLED",200);
        mvc.perform(get("/api/riders/"+id(rider)+"/offers").header("Authorization",tok(rider)))
            .andExpect(status().isOk()).andExpect(jsonPath("$.offers.length()").value(0));
        assertThat(db.queryForObject("SELECT load_count FROM actors WHERE id=?",Integer.class,id(rider))).isZero();
    }
    @Test void concurrentCreationAndCapacity()throws Exception{
        var a=seed(1,1,2);var rider=a.get("riders").get(0);
        try(var pool=Executors.newVirtualThreadPerTaskExecutor()){
            List<Future<String>> attempts=new ArrayList<>();
            for(int i=0;i<12;i++)attempts.add(pool.submit(()->id(parse(create(a,"parallel")))));
            Set<String> distinct=new HashSet<>();for(var f:attempts)distinct.add(f.get(10,TimeUnit.SECONDS));
            assertThat(distinct).hasSize(1);
            List<Future<String>> ready=new ArrayList<>();for(int i=0;i<5;i++)ready.add(pool.submit(()->ready(a)));
            for(var f:ready)f.get(10,TimeUnit.SECONDS);
            long end=Values.now()+6000;
            while(Values.now()<end&&db.queryForObject("SELECT COUNT(*) FROM offers WHERE status='PENDING'",Integer.class)<2)Thread.sleep(50);
            assertThat(db.queryForObject("SELECT COUNT(*) FROM offers WHERE status='PENDING'",Integer.class)).isEqualTo(2);
            assertThat(db.queryForObject("SELECT load_count FROM actors WHERE id=?",Integer.class,id(rider))).isEqualTo(2);
            String offer=db.queryForObject("SELECT MIN(id) FROM offers WHERE status='PENDING'",String.class);
            List<Future<Integer>> accepts=new ArrayList<>();for(int i=0;i<12;i++)accepts.add(pool.submit(()->mvc.perform(post("/api/riders/"+id(rider)+"/offers/"+offer+"/accept").header("Authorization",tok(rider))).andReturn().getResponse().getStatus()));
            for(var f:accepts)assertThat(f.get(10,TimeUnit.SECONDS)).isEqualTo(200);
            assertThat(db.queryForObject("SELECT COUNT(*) FROM orders WHERE rider_id=?",Integer.class,id(rider))).isEqualTo(1);
            assertThat(db.queryForObject("SELECT load_count FROM actors WHERE id=?",Integer.class,id(rider))).isEqualTo(2);
        }
    }
    @Test void expiredOfferMovesToNextAndOfflineExcluded()throws Exception{
        var a=seed(3,1,1);var riders=a.get("riders");String first=id(riders.get(0)),offline=id(riders.get(1));
        db.update("UPDATE rider_locations SET seen_at=? WHERE rider_id=?",Values.now()-61000,offline);
        String order=ready(a);var offer=waitOffer(riders.get(0),order);String offerId=offer.get("offer_id").asText();
        db.update("UPDATE offers SET expires_at=? WHERE id=?",Values.now()-1,offerId);
        db.update("UPDATE dispatch_jobs SET due_at=? WHERE order_id=?",Values.now()-1,order);
        mvc.perform(post("/api/riders/"+first+"/offers/"+offerId+"/accept").header("Authorization",tok(riders.get(0)))).andExpect(status().isConflict());
        waitOffer(riders.get(2),order);
        assertThat(db.queryForObject("SELECT load_count FROM actors WHERE id=?",Integer.class,first)).isZero();
        assertThat(db.queryForObject("SELECT COUNT(*) FROM offers WHERE rider_id=?",Integer.class,offline)).isZero();
    }
}
