package com.pedidos360.rabbit_admin.dto;

/**
 * Solicitud de creación de cola. Solo "name" es obligatorio; el resto es opcional.
 * Compatible con el formato anterior: { "name": "q.mi.cola" }.
 */
public class QueueRequest {
    private String name;
    private Boolean durable;
    private String deadLetterExchange;
    private String deadLetterRoutingKey;
    private Long messageTtlMs;

    public String getName() { return name; }
    public void setName(String name) { this.name = name; }
    public Boolean getDurable() { return durable; }
    public void setDurable(Boolean durable) { this.durable = durable; }
    public String getDeadLetterExchange() { return deadLetterExchange; }
    public void setDeadLetterExchange(String deadLetterExchange) { this.deadLetterExchange = deadLetterExchange; }
    public String getDeadLetterRoutingKey() { return deadLetterRoutingKey; }
    public void setDeadLetterRoutingKey(String deadLetterRoutingKey) { this.deadLetterRoutingKey = deadLetterRoutingKey; }
    public Long getMessageTtlMs() { return messageTtlMs; }
    public void setMessageTtlMs(Long messageTtlMs) { this.messageTtlMs = messageTtlMs; }
}
