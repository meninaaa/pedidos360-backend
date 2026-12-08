package com.pedidos360.rabbit_admin.dto;

/** Solicitud de creación de exchange. type: direct | topic | fanout (por defecto direct). */
public class ExchangeRequest {
    private String name;
    private String type;
    private Boolean durable;

    public String getName() { return name; }
    public void setName(String name) { this.name = name; }
    public String getType() { return type; }
    public void setType(String type) { this.type = type; }
    public Boolean getDurable() { return durable; }
    public void setDurable(Boolean durable) { this.durable = durable; }
}
