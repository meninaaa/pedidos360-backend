package com.pedidos360.rabbit_admin.exception;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.amqp.AmqpConnectException;
import org.springframework.amqp.AmqpException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.server.ResponseStatusException;

import java.util.Map;

@RestControllerAdvice
public class GlobalExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(GlobalExceptionHandler.class);

    /** Nombre vacío, tipo de exchange inválido, configuración inválida -> HTTP 400 y no se toca el broker. */
    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseEntity<Object> handleBadRequest(IllegalArgumentException ex) {
        return ResponseEntity.badRequest().body(Map.of("error", ex.getMessage()));
    }

    @ExceptionHandler(HttpMessageNotReadableException.class)
    public ResponseEntity<Object> handleUnreadable(HttpMessageNotReadableException ex) {
        return ResponseEntity.badRequest().body(Map.of("error", "El cuerpo de la solicitud no es un JSON válido"));
    }

    /** Intento de eliminar un recurso de la topología base del sistema. */
    @ExceptionHandler(IllegalStateException.class)
    public ResponseEntity<Object> handleReserved(IllegalStateException ex) {
        return ResponseEntity.status(HttpStatus.CONFLICT).body(Map.of("error", ex.getMessage()));
    }

    @ExceptionHandler(ResponseStatusException.class)
    public ResponseEntity<Object> handleStatus(ResponseStatusException ex) {
        return ResponseEntity.status(ex.getStatusCode()).body(Map.of("error", String.valueOf(ex.getReason())));
    }

    @ExceptionHandler(AmqpConnectException.class)
    public ResponseEntity<Object> handleConnect(AmqpConnectException ex) {
        log.error("No se pudo conectar con RabbitMQ: {}", ex.getMessage());
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                .body(Map.of("error", "No se pudo conectar con el clúster RabbitMQ"));
    }

    /** Errores del broker (por ejemplo PRECONDITION_FAILED al redeclarar una cola con otros argumentos). */
    @ExceptionHandler(AmqpException.class)
    public ResponseEntity<Object> handleAmqp(AmqpException ex) {
        log.error("Error del broker RabbitMQ: {}", ex.getMessage());
        return ResponseEntity.status(HttpStatus.CONFLICT)
                .body(Map.of("error", "El broker rechazó la operación", "detail", String.valueOf(ex.getMessage())));
    }
}
