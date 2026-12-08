package com.pedidos360.rabbit_admin.service;

import com.pedidos360.rabbit_admin.dto.BindingRequest;
import com.pedidos360.rabbit_admin.dto.ExchangeRequest;
import com.pedidos360.rabbit_admin.dto.QueueRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.amqp.core.AmqpAdmin;
import org.springframework.amqp.core.Binding;
import org.springframework.amqp.core.DirectExchange;
import org.springframework.amqp.core.Exchange;
import org.springframework.amqp.core.ExchangeBuilder;
import org.springframework.amqp.core.Queue;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestTemplate;
import org.springframework.web.server.ResponseStatusException;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Administración de la topología del clúster RabbitMQ (colas, exchanges y bindings).
 * Escritura: AmqpAdmin (declare / delete). Lectura: API HTTP del Management UI.
 */
@Service
public class RabbitAdminService {

    private static final Logger log = LoggerFactory.getLogger(RabbitAdminService.class);

    /** Letras, números, punto, guion, guion bajo y dos puntos. */
    private static final Pattern NOMBRE_VALIDO = Pattern.compile("^[A-Za-z0-9._:\\-]{1,255}$");
    private static final Set<String> TIPOS_EXCHANGE = Set.of("direct", "topic", "fanout");

    /** Topología base del sistema: no se permite eliminarla desde la API para no romper el flujo de pedidos. */
    private static final Set<String> RECURSOS_RESERVADOS = Set.of(
            "cmd.direct", "cmd.topic", "cmd.dead.dlx",
            "q.cmd.email", "q.cmd.kitchen", "q.cmd.invoice",
            "q.cmd.email.dlq", "q.cmd.kitchen.dlq", "q.cmd.invoice.dlq",
            "q.cmd.parking");

    private final AmqpAdmin amqpAdmin;
    private final RestTemplate managementClient = new RestTemplate();

    @Value("${rabbitmq.management.url:http://rabbit1-pedidos360:15672}")
    private String managementUrl;

    @Value("${rabbitmq.management.username:guest}")
    private String managementUser;

    @Value("${rabbitmq.management.password:guest}")
    private String managementPassword;

    public RabbitAdminService(AmqpAdmin amqpAdmin) {
        this.amqpAdmin = amqpAdmin;
    }

    // ------------------------------------------------------------------ COLAS

    public void createQueue(String queueName) {
        QueueRequest request = new QueueRequest();
        request.setName(queueName);
        createQueue(request);
    }

    public void createQueue(QueueRequest request) {
        String name = validarNombre(request == null ? null : request.getName(), "cola");
        boolean durable = request.getDurable() == null || request.getDurable();

        Map<String, Object> args = new HashMap<>();
        if (request.getDeadLetterExchange() != null && !request.getDeadLetterExchange().isBlank()) {
            args.put("x-dead-letter-exchange", request.getDeadLetterExchange().trim());
            if (request.getDeadLetterRoutingKey() != null && !request.getDeadLetterRoutingKey().isBlank()) {
                args.put("x-dead-letter-routing-key", request.getDeadLetterRoutingKey().trim());
            }
        }
        if (request.getMessageTtlMs() != null) {
            if (request.getMessageTtlMs() <= 0) {
                throw new IllegalArgumentException("El TTL de mensajes debe ser mayor que 0");
            }
            args.put("x-message-ttl", request.getMessageTtlMs());
        }

        amqpAdmin.declareQueue(new Queue(name, durable, false, false, args.isEmpty() ? null : args));
        log.info("Cola declarada: {} (durable={}, args={})", name, durable, args);
    }

    public void deleteQueue(String queueName) {
        String name = validarNombre(queueName, "cola");
        if (RECURSOS_RESERVADOS.contains(name)) {
            throw new IllegalStateException("La cola '" + name + "' pertenece a la topología base y no puede eliminarse");
        }
        amqpAdmin.deleteQueue(name);
        log.info("Cola eliminada: {}", name);
    }

    // -------------------------------------------------------------- EXCHANGES

    public void createDirectExchange(String exchangeName) {
        ExchangeRequest request = new ExchangeRequest();
        request.setName(exchangeName);
        request.setType("direct");
        createExchange(request);
    }

    public void createExchange(ExchangeRequest request) {
        String name = validarNombre(request == null ? null : request.getName(), "exchange");
        String type = request.getType() == null || request.getType().isBlank()
                ? "direct" : request.getType().trim().toLowerCase();
        if (!TIPOS_EXCHANGE.contains(type)) {
            throw new IllegalArgumentException("Tipo de exchange inválido: '" + type + "'. Use direct, topic o fanout");
        }
        boolean durable = request.getDurable() == null || request.getDurable();

        Exchange exchange = ExchangeBuilder.directExchange(name).durable(durable).build();
        switch (type) {
            case "topic" -> exchange = ExchangeBuilder.topicExchange(name).durable(durable).build();
            case "fanout" -> exchange = ExchangeBuilder.fanoutExchange(name).durable(durable).build();
            default -> exchange = new DirectExchange(name, durable, false);
        }
        amqpAdmin.declareExchange(exchange);
        log.info("Exchange declarado: {} (tipo={}, durable={})", name, type, durable);
    }

    public void deleteExchange(String exchangeName) {
        String name = validarNombre(exchangeName, "exchange");
        if (RECURSOS_RESERVADOS.contains(name)) {
            throw new IllegalStateException("El exchange '" + name + "' pertenece a la topología base y no puede eliminarse");
        }
        amqpAdmin.deleteExchange(name);
        log.info("Exchange eliminado: {}", name);
    }

    // --------------------------------------------------------------- BINDINGS

    public void createBinding(BindingRequest request) {
        Binding binding = construirBinding(request);
        amqpAdmin.declareBinding(binding);
        log.info("Binding creado: {} -> {} (routingKey='{}')",
                binding.getExchange(), binding.getDestination(), binding.getRoutingKey());
    }

    public void deleteBinding(BindingRequest request) {
        Binding binding = construirBinding(request);
        amqpAdmin.removeBinding(binding);
        log.info("Binding eliminado: {} -> {} (routingKey='{}')",
                binding.getExchange(), binding.getDestination(), binding.getRoutingKey());
    }

    private Binding construirBinding(BindingRequest request) {
        if (request == null) {
            throw new IllegalArgumentException("El cuerpo de la solicitud es obligatorio");
        }
        String exchange = validarNombre(request.getExchange(), "exchange");
        String queue = validarNombre(request.getQueue(), "cola");
        String routingKey = request.getRoutingKey() == null ? "" : request.getRoutingKey().trim();
        return new Binding(queue, Binding.DestinationType.QUEUE, exchange, routingKey, null);
    }

    // ---------------------------------------------------- CONSULTA (MANAGEMENT)

    public List<Map<String, Object>> listQueues() {
        List<Map<String, Object>> raw = consultarManagement("/api/queues/{vhost}");
        List<Map<String, Object>> result = new ArrayList<>();
        for (Map<String, Object> q : raw) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("name", q.get("name"));
            item.put("durable", q.get("durable"));
            item.put("messages", q.get("messages"));
            item.put("messagesReady", q.get("messages_ready"));
            item.put("messagesUnacked", q.get("messages_unacknowledged"));
            item.put("consumers", q.get("consumers"));
            item.put("node", q.get("node"));
            item.put("arguments", q.get("arguments"));
            item.put("reserved", RECURSOS_RESERVADOS.contains(String.valueOf(q.get("name"))));
            result.add(item);
        }
        return result;
    }

    public List<Map<String, Object>> listExchanges() {
        List<Map<String, Object>> raw = consultarManagement("/api/exchanges/{vhost}");
        List<Map<String, Object>> result = new ArrayList<>();
        for (Map<String, Object> e : raw) {
            String name = String.valueOf(e.get("name"));
            if (name.isEmpty() || name.startsWith("amq.")) {
                continue; // exchange por defecto y exchanges internos de RabbitMQ
            }
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("name", name);
            item.put("type", e.get("type"));
            item.put("durable", e.get("durable"));
            item.put("reserved", RECURSOS_RESERVADOS.contains(name));
            result.add(item);
        }
        return result;
    }

    public List<Map<String, Object>> listBindings() {
        List<Map<String, Object>> raw = consultarManagement("/api/bindings/{vhost}");
        List<Map<String, Object>> result = new ArrayList<>();
        for (Map<String, Object> b : raw) {
            String source = String.valueOf(b.get("source"));
            if (source.isEmpty()) {
                continue; // bindings implícitos del exchange por defecto
            }
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("exchange", source);
            item.put("destination", b.get("destination"));
            item.put("destinationType", b.get("destination_type"));
            item.put("routingKey", b.get("routing_key"));
            result.add(item);
        }
        return result;
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private List<Map<String, Object>> consultarManagement(String path) {
        HttpHeaders headers = new HttpHeaders();
        headers.setBasicAuth(managementUser, managementPassword);
        try {
            List body = managementClient
                    .exchange(managementUrl + path, HttpMethod.GET, new HttpEntity<>(headers), List.class, "/")
                    .getBody();
            return body == null ? List.of() : (List<Map<String, Object>>) body;
        } catch (RestClientException ex) {
            log.error("No se pudo consultar el Management API de RabbitMQ: {}", ex.getMessage());
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                    "No se pudo consultar el Management API de RabbitMQ");
        }
    }

    // ------------------------------------------------------------- VALIDACIÓN

    private String validarNombre(String valor, String recurso) {
        if (valor == null || valor.isBlank()) {
            throw new IllegalArgumentException("El nombre de la " + recurso + " es obligatorio");
        }
        String limpio = valor.trim();
        if (!NOMBRE_VALIDO.matcher(limpio).matches()) {
            throw new IllegalArgumentException("Nombre de " + recurso + " inválido: solo letras, números, '.', '-', '_' y ':' (máx. 255)");
        }
        return limpio;
    }
}
