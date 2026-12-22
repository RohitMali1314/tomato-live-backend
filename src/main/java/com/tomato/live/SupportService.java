package com.tomato.live;

import java.util.*;
import org.springframework.stereotype.Service;

@Service
class SupportService {
    final OrderService orders;final TrackingService tracking;final ToolRouter router;
    SupportService(OrderService orders,TrackingService tracking,ToolRouter router){this.orders=orders;this.tracking=tracking;this.router=router;}

    // Intent router calls only an allowlisted, ownership-checked tool. Answers are always rendered
    // from the tool's result, never from a generative model's guesses.
    Map<String,Object> getOrderTracking(Auth.Actor actor,String id){orders.get(actor,id);return tracking.snapshot(id);}
    String classifyDelay(Map<String,Object> order,Map<String,Object> current){
        String status=DispatchService.s(order,"status");long age=Values.now()-DispatchService.l(order,"updated_at");
        if(status.equals("DELIVERED")||status.equals("CANCELLED"))return "TERMINAL";
        if(!Boolean.TRUE.equals(order.get("paid")))return "PAYMENT_PENDING";
        if(status.equals("PLACED"))return "RESTAURANT_CONFIRMATION_PENDING";
        if(status.equals("ACCEPTED"))return age>900000?"PREPARATION_DELAY":"PREPARING";
        if(order.get("rider_id")==null)return age>60000?"DISPATCH_DELAY":"AWAITING_RIDER";
        if(!Boolean.TRUE.equals(current.get("rider_online")))return "RIDER_OFFLINE";
        return status.equals("READY")?"RIDER_EN_ROUTE_TO_PICKUP":"IN_TRANSIT";
    }
    Map<String,Object> ops(){
        List<Map<String,Object>> results=new ArrayList<>();
        for(var order:orders.activeOrders()){
            String id=DispatchService.s(order,"id");
            var facts=tracking.snapshot(id);results.add(Map.of("order_id",id,"status",facts.get("status"),"delay_reason",classifyDelay(order,facts)));
        }return Map.of("orders",results);
    }
    Map<String,Object> ask(Auth.Actor actor,Map<String,Object> input){
        String id=Values.str(input,"order_id","orderId"),question=Values.str(input,"question","message","query");
        if(question.length()>2000)throw ApiException.bad("Question too long");
        var order=orders.get(actor,id); // authorize before sending any ID to the optional planner
        boolean modelPlanned=router.plan(question,id);
        var state=getOrderTracking(actor,id);
        String reason=classifyDelay(order,state);
        String detail=switch(reason){
            case "PAYMENT_PENDING"->"Payment has not been confirmed.";
            case "RESTAURANT_CONFIRMATION_PENDING"->"The restaurant has not accepted the order yet.";
            case "PREPARATION_DELAY"->"Preparation has exceeded our 15-minute monitoring threshold.";
            case "PREPARING"->"The restaurant is preparing the food.";
            case "DISPATCH_DELAY"->"The order has been ready for more than a minute without an assigned rider.";
            case "AWAITING_RIDER"->"Dispatch is looking for an available rider.";
            case "RIDER_OFFLINE"->"No rider location update has been received in the last 60 seconds.";
            case "RIDER_EN_ROUTE_TO_PICKUP"->"A rider is assigned; pickup has not been recorded.";
            case "IN_TRANSIT"->"The rider has picked up the order.";
            default->"The order is in a final state.";
        };
        String answer="Order "+id+" is "+state.get("status")+". "+detail;
        if(!Set.of("DELIVERED","CANCELLED").contains(state.get("status"))&&state.get("eta_seconds") instanceof Number n)answer+=" Estimated arrival in "+Math.max(1,(n.longValue()+59)/60)+" minutes (approximate).";
        else if(!Set.of("DELIVERED","CANCELLED").contains(state.get("status")))answer+=" A reliable ETA is not available yet.";
        return Map.of("answer",answer,"delay_reason",reason,"order",state,"tool_calls",List.of(Map.of("name","get_order_tracking","arguments",Map.of("order_id",id)),Map.of("name","classify_delay","arguments",Map.of("order_id",id))),"mode",modelPlanned?"model_tool_call":"grounded_tool_router");
    }
}
