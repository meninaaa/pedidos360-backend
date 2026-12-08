package com.pedidos360.notify_service.listener;

import com.pedidos360.notify_service.dto.EventEnvelope;
import com.rabbitmq.client.Channel;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

@Service
public class NotificationListener {

    private static final Logger log = LoggerFactory.getLogger(NotificationListener.class);

    /** Cola de estacionamiento: conserva evidencia de los mensajes que ya pasaron por una DLQ. */
    public static final String PARKING_QUEUE = "q.cmd.parking";

    private static final int MAX_INTENTOS = 3;
    private static final long BACKOFF_MS = 300L;

    // Opcional: en las pruebas unitarias el listener se instancia sin contexto de Spring.
    @Autowired(required = false)
    private RabbitTemplate rabbitTemplate;

    // ------------------------------------------------------------------
    // CONSUMIDORES DE COMANDOS (ACK manual; error -> NACK sin requeue -> DLQ)
    // ------------------------------------------------------------------

    // 1. Consumidor de Email
    @RabbitListener(queues = "q.cmd.email")
    public void processEmailCommand(EventEnvelope<?> envelope, Channel channel, Message message) throws IOException {
        long deliveryTag = message.getMessageProperties().getDeliveryTag();

        try {
            ejecutarConReintentos("EMAIL", () -> {
                System.out.println("📩 [EMAIL] Recibido comando de notificación: " + envelope.getType());
                System.out.println("Trace ID: " + envelope.getTraceId());
                System.out.println("Payload: " + envelope.getPayload());
                System.out.println("✅ Correo enviado exitosamente al cliente.");
            });

            // Confirmación explícita (ACK)
            channel.basicAck(deliveryTag, false);

        } catch (Exception e) {
            log.error("❌ Error procesando correo tras {} intentos. Enviando a q.cmd.email.dlq: {}", MAX_INTENTOS, e.toString());
            // Rechazo explícito (NACK) sin requeue -> va a su DLQ
            channel.basicNack(deliveryTag, false, false);
        }
    }

    // 2. Consumidor de Cocina / Ticket
    @RabbitListener(queues = "q.cmd.kitchen")
    public void processKitchenCommand(EventEnvelope<?> envelope, Channel channel, Message message) throws IOException {
        long deliveryTag = message.getMessageProperties().getDeliveryTag();

        try {
            ejecutarConReintentos("COCINA", () -> {
                System.out.println("🍳 [COCINA] Recibida orden de preparación: " + envelope.getType());
                System.out.println("Trace ID: " + envelope.getTraceId());
                System.out.println("Payload: " + envelope.getPayload());
                System.out.println("✅ Ticket impreso en comanda de cocina.");
            });

            // Confirmación explícita (ACK)
            channel.basicAck(deliveryTag, false);

        } catch (Exception e) {
            log.error("❌ Error enviando comanda a cocina tras {} intentos. Enviando a q.cmd.kitchen.dlq: {}", MAX_INTENTOS, e.toString());
            channel.basicNack(deliveryTag, false, false);
        }
    }

    // 3. Consumidor de Facturación / Boleta
    @RabbitListener(queues = "q.cmd.invoice")
    public void processInvoiceCommand(EventEnvelope<?> envelope, Channel channel, Message message) throws IOException {
        long deliveryTag = message.getMessageProperties().getDeliveryTag();

        try {
            ejecutarConReintentos("FACTURACIÓN", () -> {
                System.out.println("🧾 [FACTURACIÓN] Recibida solicitud de comprobante: " + envelope.getType());
                System.out.println("Trace ID: " + envelope.getTraceId());
                System.out.println("Payload: " + envelope.getPayload());
                System.out.println("✅ Factura/Boleta emitida correctamente.");
            });

            // Confirmación explícita (ACK)
            channel.basicAck(deliveryTag, false);

        } catch (Exception e) {
            log.error("❌ Error al generar comprobante tras {} intentos. Enviando a q.cmd.invoice.dlq: {}", MAX_INTENTOS, e.toString());
            channel.basicNack(deliveryTag, false, false);
        }
    }

    // ------------------------------------------------------------------
    // CONSUMIDORES DE DLQ: registran en logs los mensajes no entregados
    // ------------------------------------------------------------------

    @RabbitListener(queues = "q.cmd.email.dlq")
    public void logDeadLetterEmail(Message message, Channel channel) throws IOException {
        registrarMensajeMuerto("q.cmd.email.dlq", message, channel);
    }

    @RabbitListener(queues = "q.cmd.kitchen.dlq")
    public void logDeadLetterKitchen(Message message, Channel channel) throws IOException {
        registrarMensajeMuerto("q.cmd.kitchen.dlq", message, channel);
    }

    @RabbitListener(queues = "q.cmd.invoice.dlq")
    public void logDeadLetterInvoice(Message message, Channel channel) throws IOException {
        registrarMensajeMuerto("q.cmd.invoice.dlq", message, channel);
    }

    /**
     * Registra el mensaje no entregado (cuerpo, cola de origen, motivo, nº de rechazos) y lo traslada a la cola
     * de estacionamiento para que quede evidencia revisable en el Management UI. Luego confirma con ACK
     * para que la DLQ no se re-procese en bucle.
     */
    void registrarMensajeMuerto(String dlq, Message message, Channel channel) throws IOException {
        long deliveryTag = message.getMessageProperties().getDeliveryTag();

        String cuerpo = new String(message.getBody(), StandardCharsets.UTF_8);
        String colaOrigen = "desconocida";
        String motivo = "desconocido";
        Object count = "?";

        Object xDeath = message.getMessageProperties().getHeaders().get("x-death");
        if (xDeath instanceof List<?> lista && !lista.isEmpty() && lista.get(0) instanceof Map<?, ?> primero) {
            colaOrigen = String.valueOf(primero.get("queue"));
            motivo = String.valueOf(primero.get("reason"));
            count = primero.get("count");
        }

        log.error("☠️ [DLQ] Mensaje NO ENTREGADO en {} | origen={} | motivo={} | rechazos={} | body={}",
                dlq, colaOrigen, motivo, count, cuerpo);

        try {
            if (rabbitTemplate != null) {
                rabbitTemplate.send("", PARKING_QUEUE, message);
            }
        } catch (Exception e) {
            log.error("No se pudo trasladar el mensaje a {}: {}. Queda registrado en este log.", PARKING_QUEUE, e.getMessage());
        }

        channel.basicAck(deliveryTag, false);
    }

    // ------------------------------------------------------------------

    /** Reintentos acotados (3 intentos con espera creciente); si persiste el fallo relanza la excepción. */
    private void ejecutarConReintentos(String etiqueta, Runnable tarea) {
        RuntimeException ultimo = null;
        for (int intento = 1; intento <= MAX_INTENTOS; intento++) {
            try {
                tarea.run();
                return;
            } catch (RuntimeException e) {
                ultimo = e;
                log.warn("⚠️ [{}] Intento {}/{} fallido: {}", etiqueta, intento, MAX_INTENTOS, e.toString());
                if (intento < MAX_INTENTOS) {
                    try {
                        Thread.sleep(BACKOFF_MS * intento);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                }
            }
        }
        throw ultimo != null ? ultimo : new IllegalStateException("Procesamiento interrumpido");
    }
}
