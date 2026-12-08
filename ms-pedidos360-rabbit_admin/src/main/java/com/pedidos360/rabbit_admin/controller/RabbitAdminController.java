package com.pedidos360.rabbit_admin.controller;

import com.pedidos360.rabbit_admin.dto.BindingRequest;
import com.pedidos360.rabbit_admin.dto.ExchangeRequest;
import com.pedidos360.rabbit_admin.dto.QueueRequest;
import com.pedidos360.rabbit_admin.service.RabbitAdminService;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

/**
 * API REST del administrador de RabbitMQ. Todas las rutas exigen rol Admin (ver SecurityConfig).
 * Base: /api/admin/rabbit
 */
@RestController
@RequestMapping("/api/admin/rabbit")
public class RabbitAdminController {

    private final RabbitAdminService adminService;

    public RabbitAdminController(RabbitAdminService adminService) {
        this.adminService = adminService;
    }

    // ---- Colas
    @GetMapping("/queues")
    public ResponseEntity<List<Map<String, Object>>> listQueues() {
        return ResponseEntity.ok(adminService.listQueues());
    }

    @PostMapping("/queues")
    public ResponseEntity<Map<String, String>> createQueue(@RequestBody QueueRequest request) {
        adminService.createQueue(request);
        return ResponseEntity.status(HttpStatus.CREATED)
                .body(Map.of("message", "Cola creada exitosamente: " + request.getName().trim()));
    }

    @DeleteMapping("/queues/{name}")
    public ResponseEntity<Map<String, String>> deleteQueue(@PathVariable String name) {
        adminService.deleteQueue(name);
        return ResponseEntity.ok(Map.of("message", "Cola eliminada: " + name));
    }

    // ---- Exchanges
    @GetMapping("/exchanges")
    public ResponseEntity<List<Map<String, Object>>> listExchanges() {
        return ResponseEntity.ok(adminService.listExchanges());
    }

    @PostMapping("/exchanges")
    public ResponseEntity<Map<String, String>> createExchange(@RequestBody ExchangeRequest request) {
        adminService.createExchange(request);
        return ResponseEntity.status(HttpStatus.CREATED)
                .body(Map.of("message", "Exchange creado exitosamente: " + request.getName().trim()));
    }

    @DeleteMapping("/exchanges/{name}")
    public ResponseEntity<Map<String, String>> deleteExchange(@PathVariable String name) {
        adminService.deleteExchange(name);
        return ResponseEntity.ok(Map.of("message", "Exchange eliminado: " + name));
    }

    // ---- Bindings
    @GetMapping("/bindings")
    public ResponseEntity<List<Map<String, Object>>> listBindings() {
        return ResponseEntity.ok(adminService.listBindings());
    }

    @PostMapping("/bindings")
    public ResponseEntity<Map<String, String>> createBinding(@RequestBody BindingRequest request) {
        adminService.createBinding(request);
        return ResponseEntity.status(HttpStatus.CREATED).body(Map.of("message", "Binding creado exitosamente"));
    }

    /** DELETE /bindings?exchange=&queue=&routingKey= */
    @DeleteMapping("/bindings")
    public ResponseEntity<Map<String, String>> deleteBinding(@RequestParam String exchange,
                                                             @RequestParam String queue,
                                                             @RequestParam(defaultValue = "") String routingKey) {
        BindingRequest request = new BindingRequest();
        request.setExchange(exchange);
        request.setQueue(queue);
        request.setRoutingKey(routingKey);
        adminService.deleteBinding(request);
        return ResponseEntity.ok(Map.of("message", "Binding eliminado"));
    }
}
