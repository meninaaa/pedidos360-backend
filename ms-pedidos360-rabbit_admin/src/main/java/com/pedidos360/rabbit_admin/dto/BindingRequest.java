package com.pedidos360.rabbit_admin.dto;

/** Binding exchange -> cola con una routing key. */
public class BindingRequest {
    private String exchange;
    private String queue;
    private String routingKey;

    public String getExchange() { return exchange; }
    public void setExchange(String exchange) { this.exchange = exchange; }
    public String getQueue() { return queue; }
    public void setQueue(String queue) { this.queue = queue; }
    public String getRoutingKey() { return routingKey; }
    public void setRoutingKey(String routingKey) { this.routingKey = routingKey; }
}
