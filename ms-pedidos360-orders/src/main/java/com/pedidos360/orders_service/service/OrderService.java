package com.pedidos360.orders_service.service;

import com.pedidos360.orders_service.dto.OrderEventDTO;
import com.pedidos360.orders_service.dto.OrderItemDTO;
import com.pedidos360.orders_service.entity.Order;
import com.pedidos360.orders_service.repository.OrderRepository;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestTemplate;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

@Service
public class OrderService {

    private final OrderRepository orderRepository;
    private final RabbitTemplate rabbitTemplate;
    private final KafkaTemplate<String, OrderEventDTO> kafkaTemplate;
    private final RestTemplate restTemplate;

    @Value("${CATALOG_SERVICE_URL:http://catalog-pedidos360:8082}")
    private String catalogUrl;

    // Clave compartida con ms-catalog para llamadas internas cuando no hay JWT de usuario
    // (por ejemplo, el retorno público de Transbank que confirma el pago).
    @Value("${INTERNAL_API_KEY:}")
    private String internalApiKey;

    public OrderService(OrderRepository orderRepository,
                        RabbitTemplate rabbitTemplate,
                        KafkaTemplate<String, OrderEventDTO> kafkaTemplate,
                        RestTemplate restTemplate) {
        this.orderRepository = orderRepository;
        this.rabbitTemplate = rabbitTemplate;
        this.kafkaTemplate = kafkaTemplate;
        this.restTemplate = restTemplate;
    }

    public Order createOrder(Order order) {
        order.setStatus(Order.OrderStatus.CREADO);
        if (order.getTotal() == null) {
            order.setTotal(0.0);
        }
        Order savedOrder = orderRepository.save(order);

        publicarEventoKafka(savedOrder);
        enviarNotificacionRabbitMQ(savedOrder.getId(), "Su pedido #" + savedOrder.getId() + " ha sido creado.");

        return savedOrder;
    }

    public List<Order> getOrdersByCustomer(String customerId) {
        return orderRepository.findByCustomerId(customerId);
    }

    public Order updateOrderStatus(Long orderId, Order.OrderStatus newStatus) {
        Order order = orderRepository.findById(orderId)
                .orElseThrow(() -> new RuntimeException("Pedido no encontrado"));

        if (newStatus == Order.OrderStatus.DESPACHADO &&
            order.getStatus() != Order.OrderStatus.ACEPTADO &&
            order.getStatus() != Order.OrderStatus.EN_PREPARACION) {
            throw new IllegalStateException("Error de negocio: No se puede despachar un pedido que no ha sido aceptado.");
        }

        order.setStatus(newStatus);
        Order updatedOrder = orderRepository.save(order);

        if (newStatus == Order.OrderStatus.ACEPTADO) {
            coordinarDescuentoStock(updatedOrder);
        }

        publicarEventoKafka(updatedOrder);

        if (newStatus == Order.OrderStatus.ACEPTADO || newStatus == Order.OrderStatus.DESPACHADO) {
            enviarNotificacionRabbitMQ(updatedOrder.getId(), "El estado de su pedido #" + updatedOrder.getId() + " cambió a: " + newStatus);
        }

        if (newStatus == Order.OrderStatus.ACEPTADO) {
            enviarComandoRabbitMQ("kitchen.ticket", "KITCHEN_TICKET", updatedOrder.getId(),
                    "Preparar pedido #" + updatedOrder.getId());
        }
        if (newStatus == Order.OrderStatus.DESPACHADO) {
            enviarComandoRabbitMQ("invoice.gen", "INVOICE_GENERATION", updatedOrder.getId(),
                    "Emitir comprobante del pedido #" + updatedOrder.getId());
        }

        return updatedOrder;
    }

    private void coordinarDescuentoStock(Order order) {
        try {
            System.out.println("[STOCK] Iniciando descuento de stock para el pedido: " + order.getId());
            Long productId = order.getProductId();

            if (productId != null) {
                int quantity = 1;
                String url = catalogUrl + "/api/catalog/products/" + productId + "/reduce-stock?quantity=" + quantity;

                ServletRequestAttributes attributes = (ServletRequestAttributes) RequestContextHolder.getRequestAttributes();
                HttpHeaders headers = new HttpHeaders();

                if (attributes != null) {
                    HttpServletRequest request = attributes.getRequest();
                    java.util.Enumeration<String> headerNames = request.getHeaderNames();
                    boolean hasAuth = false;

                    while (headerNames != null && headerNames.hasMoreElements()) {
                        String headerName = headerNames.nextElement();
                        if (headerName.toLowerCase().contains("authorization")) {
                            hasAuth = true;
                            String authHeader = request.getHeader(headerName);
                            headers.set(HttpHeaders.AUTHORIZATION, authHeader);
                            break;
                        }
                    }

                    if (!hasAuth) {
                        System.err.println("[WARN] ms-orders no recibió cabecera Authorization; se usa la clave interna.");
                    }
                }

                // Sin JWT (flujo de pago Webpay) o como respaldo: autenticación servicio-a-servicio.
                if (internalApiKey != null && !internalApiKey.isBlank()) {
                    headers.set("X-Internal-Key", internalApiKey);
                }

                HttpEntity<Void> entity = new HttpEntity<>(headers);
                restTemplate.exchange(url, HttpMethod.PUT, entity, Void.class);
                System.out.println("[STOCK] Descuento exitoso del producto ID " + productId);
            } else {
                System.err.println("[WARN] El pedido no tiene un producto asociado.");
            }
        } catch (Exception e) {
            System.err.println("[ERROR] Error al coordinar stock con el catálogo: " + e.getMessage());
        }
    }

    private OrderEventDTO construirEventoKafka(Order order) {
        return construirEventoKafka(order, LocalDateTime.now());
    }

    private OrderEventDTO construirEventoKafka(Order order, LocalDateTime momento) {
        OrderEventDTO event = new OrderEventDTO();
        event.setId(order.getId());
        event.setCustomerId(order.getCustomerId());
        event.setStatus(order.getStatus().name());
        event.setTotal(order.getTotal());
        event.setEventType("ORDER_EVENT");
        event.setActor("SYSTEM");
        event.setCreatedAt(order.getCreatedAt());
        event.setEventTimestamp(momento);

        List<OrderItemDTO> itemDTOs = new ArrayList<>();
        if (order.getItems() != null && !order.getItems().isEmpty()) {
            order.getItems().forEach(item ->
                itemDTOs.add(new OrderItemDTO(
                    item.getProductId(),
                    null,
                    item.getQuantity(),
                    null
                ))
            );
        } else if (order.getProductId() != null) {
            itemDTOs.add(new OrderItemDTO(order.getProductId(), null, 1, order.getTotal()));
        }
        event.setItems(itemDTOs);
        return event;
    }

    public void publicarEventoKafka(Order order) {
        try {
            OrderEventDTO event = construirEventoKafka(order);
            String key = String.valueOf(order.getId());
            registrarResultadoEnvio(kafkaTemplate.send("orders.events", key, event), "orders.events", key);
            registrarResultadoEnvio(kafkaTemplate.send("audit.timeline", key, event), "audit.timeline", key);
            System.out.println("[KAFKA] Evento emitido: Pedido " + order.getId() + " cambió a " + order.getStatus());
        } catch (Exception e) {
            System.err.println("[ERROR] Error al publicar evento Kafka: " + e.getMessage());
        }
    }

    private void registrarResultadoEnvio(java.util.concurrent.CompletableFuture<?> futuro, String topico, String key) {
        if (futuro == null) {
            return;
        }
        futuro.whenComplete((resultado, error) -> {
            if (error != null) {
                System.err.println("[ERROR] Kafka no confirmó el envío a " + topico + " (key=" + key + "): " + error.getMessage());
            }
        });
    }

    public void publicarEventoKafkaSincrono(Order order) throws Exception {
        publicarEventoKafkaSincrono(order, LocalDateTime.now());
    }

    /** Variante con momento explícito: solo la usa la carga inicial para simular un historial con tiempos realistas. */
    public void publicarEventoKafkaSincrono(Order order, LocalDateTime momento) throws Exception {
        OrderEventDTO event = construirEventoKafka(order, momento);
        String key = String.valueOf(order.getId());
        kafkaTemplate.send("orders.events", key, event).get(5, TimeUnit.SECONDS);
        kafkaTemplate.send("audit.timeline", key, event).get(5, TimeUnit.SECONDS);
    }

    private void enviarComandoRabbitMQ(String routingKey, String tipo, Long orderId, String mensaje) {
        try {
            Map<String, Object> envelope = new HashMap<>();
            envelope.put("type", tipo);
            envelope.put("eventId", UUID.randomUUID().toString());
            envelope.put("timestamp", LocalDateTime.now().toString());
            envelope.put("traceId", UUID.randomUUID().toString());
            envelope.put("correlationId", orderId.toString());

            Map<String, String> payload = new HashMap<>();
            payload.put("mensaje", mensaje);
            envelope.put("payload", payload);

            rabbitTemplate.convertAndSend("cmd.direct", routingKey, envelope);
        } catch (Exception e) {
            System.err.println("[ERROR] No se pudo publicar el comando " + routingKey + " en RabbitMQ: " + e.getMessage());
        }
    }

    private void enviarNotificacionRabbitMQ(Long orderId, String mensaje) {
        Map<String, Object> envelope = new HashMap<>();
        envelope.put("type", "EMAIL_NOTIFICATION");
        envelope.put("eventId", UUID.randomUUID().toString());
        envelope.put("timestamp", LocalDateTime.now().toString());
        envelope.put("traceId", UUID.randomUUID().toString());
        envelope.put("correlationId", orderId.toString());

        Map<String, String> payload = new HashMap<>();
        payload.put("mensaje", mensaje);
        envelope.put("payload", payload);

        rabbitTemplate.convertAndSend("cmd.direct", "email.send", envelope);
    }
}