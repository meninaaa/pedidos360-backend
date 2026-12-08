package com.pedidos360.report_service.service;

import com.pedidos360.report_service.dto.OrderEventDTO;
import com.pedidos360.report_service.dto.OrderItemDTO;
import com.pedidos360.report_service.entity.OrderEventLog;
import com.pedidos360.report_service.repository.OrderEventLogRepository;
import jakarta.annotation.PostConstruct;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;

@Service
public class ReportMetricsService {

    private final OrderEventLogRepository repository;

    private double ventasTotales = 0.0;
    private int pedidosActivos = 0;
    private double promedioLeadTime = 0.0;

    private final Map<Long, Instant> fechaCreacionPorPedido = new ConcurrentHashMap<>();
    private final Map<Long, java.util.Map<String, Object>> productosVendidos = new ConcurrentHashMap<>();
    private long cantidadEntregados = 0;
    private double sumaLeadTimeHoras = 0.0;

    public ReportMetricsService(OrderEventLogRepository repository) {
        this.repository = repository;
    }

    @PostConstruct
    public void reconstruirEstadoDesdeBaseDeDatos() {
        List<OrderEventLog> historico = repository.findAllByOrderByEventTimestampAsc();
        for (OrderEventLog evento : historico) {
            aplicarEvento(
                    evento.getOrderId(),
                    evento.getStatus(),
                    evento.getTotal() != null ? evento.getTotal() : 0.0,
                    evento.getEventTimestamp()
            );
        }
        System.out.println("[REPORT] Estado de métricas reconstruido desde " + historico.size() + " eventos persistidos");
    }

    @Transactional
    public void procesarEventoPedido(OrderEventDTO event) {
        if (event == null || event.getId() == null || event.getStatus() == null || event.getStatus().isBlank()) {
            throw new IllegalArgumentException("Evento de pedido inválido para reportería: id y status son obligatorios");
        }

        Long orderId = event.getId();
        String customerId = event.getCustomerId() != null ? event.getCustomerId() : "";
        String status = event.getStatus();
        double total = event.getTotal() != null ? event.getTotal() : 0.0;
        Instant timestamp = event.getEventTimestamp() != null
                ? event.getEventTimestamp().toInstant(ZoneOffset.UTC)
                : Instant.now();

        repository.save(new OrderEventLog(orderId, customerId, status, total, timestamp));
        aplicarEvento(orderId, status, total, timestamp);
        acumularTopProductos(event);

        System.out.println("[KAFKA BI] Métricas actualizadas: Activos=" + pedidosActivos
                + " | Ventas=" + ventasTotales
                + " | LeadTime=" + promedioLeadTime);
    }

    private synchronized void aplicarEvento(Long orderId, String status, double total, Instant timestamp) {
        if (orderId == null || status == null) return;

        switch (status) {
            case "CREADO" -> {
                pedidosActivos++;
                fechaCreacionPorPedido.put(orderId, timestamp);
            }
            case "ENTREGADO" -> {
                if (pedidosActivos > 0) {
                    pedidosActivos--;
                }
                ventasTotales += total;
                Instant creacion = fechaCreacionPorPedido.remove(orderId);
                if (creacion != null) {
                    double horas = Math.max(0, Duration.between(creacion, timestamp).toMillis()) / 3_600_000.0;
                    cantidadEntregados++;
                    sumaLeadTimeHoras += horas;
                    promedioLeadTime = sumaLeadTimeHoras / cantidadEntregados;
                }
            }
            case "CANCELADO" -> {
                if (pedidosActivos > 0) {
                    pedidosActivos--;
                }
                fechaCreacionPorPedido.remove(orderId);
            }
            default -> {
                // ACEPTADO, EN_PREPARACION, DESPACHADO: no alteran contadores agregados
            }
        }
    }

    private void acumularTopProductos(OrderEventDTO event) {
        if (!"ENTREGADO".equalsIgnoreCase(event.getStatus()) || event.getItems() == null) {
            return;
        }
        for (OrderItemDTO item : event.getItems()) {
            if (item.getProductId() == null) continue;
            productosVendidos.compute(item.getProductId(), (id, actual) -> {
                java.util.Map<String, Object> entry = actual != null ? actual : new HashMap<>();
                String nombre = (item.getProductName() != null && !item.getProductName().isBlank())
                        ? item.getProductName()
                        : "Producto #" + id;
                int cantidadPrevia = (int) entry.getOrDefault("cantidad", 0);
                int cantidadNueva = item.getQuantity() != null ? item.getQuantity() : 0;

                entry.put("productId", id);
                entry.put("nombre", nombre);
                entry.put("cantidad", cantidadPrevia + cantidadNueva);
                return entry;
            });
        }
    }

    public java.util.Map<String, Object> getMetrics() {
        java.util.Map<String, Object> metrics = new HashMap<>();
        metrics.put("promedioLeadTime", promedioLeadTime);
        metrics.put("promedioLeadTimeMinutos", promedioLeadTime * 60.0);
        metrics.put("pedidosEntregados", cantidadEntregados);
        metrics.put("pedidosActivos", pedidosActivos);
        metrics.put("ventasTotales", ventasTotales);
        return metrics;
    }

    public List<java.util.Map<String, Object>> getVentasPorHora() {
        List<OrderEventLog> eventos = repository.findAllByOrderByEventTimestampAsc();
        Map<String, double[]> agregadoPorHora = new TreeMap<>();
        DateTimeFormatter formatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:00").withZone(ZoneOffset.UTC);

        for (OrderEventLog e : eventos) {
            if ("ENTREGADO".equals(e.getStatus())) {
                String hora = formatter.format(e.getEventTimestamp());
                agregadoPorHora.computeIfAbsent(hora, k -> new double[2]);
                agregadoPorHora.get(hora)[0] += e.getTotal() != null ? e.getTotal() : 0;
                agregadoPorHora.get(hora)[1] += 1;
            }
        }

        List<java.util.Map<String, Object>> resultado = new ArrayList<>();
        for (java.util.Map.Entry<String, double[]> entry : agregadoPorHora.entrySet()) {
            java.util.Map<String, Object> punto = new HashMap<>();
            punto.put("hora", entry.getKey());
            punto.put("ventas", entry.getValue()[0]);
            punto.put("pedidos", (int) entry.getValue()[1]);
            resultado.add(punto);
        }
        return resultado;
    }

    /** Lead time real por pedido entregado (CREADO -> ENTREGADO), calculado desde report_logs. */
    public List<java.util.Map<String, Object>> getLeadTimeTrend() {
        List<OrderEventLog> eventos = repository.findAllByOrderByEventTimestampAsc();
        Map<Long, Instant> creacionPorPedido = new HashMap<>();
        List<java.util.Map<String, Object>> resultado = new ArrayList<>();

        for (OrderEventLog e : eventos) {
            if ("CREADO".equals(e.getStatus())) {
                creacionPorPedido.put(e.getOrderId(), e.getEventTimestamp());
            } else if ("ENTREGADO".equals(e.getStatus())) {
                Instant inicio = creacionPorPedido.get(e.getOrderId());
                if (inicio != null) {
                    double horas = Math.max(0, Duration.between(inicio, e.getEventTimestamp()).toMillis()) / 3_600_000.0;

                    java.util.Map<String, Object> punto = new HashMap<>();
                    punto.put("orderId", e.getOrderId());
                    punto.put("entregadoEn", e.getEventTimestamp().toString());
                    punto.put("leadTimeHoras", horas);
                    punto.put("leadTimeMinutos", horas * 60.0);
                    resultado.add(punto);
                }
            }
        }
        return resultado;
    }

    public List<java.util.Map<String, Object>> getTopProductos() {
        return productosVendidos.values().stream()
                .sorted((a, b) -> Integer.compare(
                        (int) b.get("cantidad"),
                        (int) a.get("cantidad")))
                .limit(5)
                .toList();
    }
}