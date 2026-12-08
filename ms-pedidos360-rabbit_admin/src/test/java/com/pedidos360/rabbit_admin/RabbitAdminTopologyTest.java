package com.pedidos360.rabbit_admin;

import com.pedidos360.rabbit_admin.dto.BindingRequest;
import com.pedidos360.rabbit_admin.dto.ExchangeRequest;
import com.pedidos360.rabbit_admin.service.RabbitAdminService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.amqp.core.AmqpAdmin;
import org.springframework.amqp.core.Binding;
import org.springframework.amqp.core.Exchange;
import org.springframework.amqp.core.TopicExchange;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

/** Exchanges, bindings y protección de la topología base del administrador de RabbitMQ. */
@ExtendWith(MockitoExtension.class)
class RabbitAdminTopologyTest {

    @Mock
    private AmqpAdmin amqpAdmin;

    @InjectMocks
    private RabbitAdminService service;

    @Test
    void cuandoCrearExchangeTopic_entoncesDeclaraExchangeTopic() {
        ExchangeRequest request = new ExchangeRequest();
        request.setName("ex.prueba.topic");
        request.setType("topic");

        service.createExchange(request);

        verify(amqpAdmin, times(1)).declareExchange(argThat((Exchange e) ->
                e instanceof TopicExchange && "ex.prueba.topic".equals(e.getName())));
    }

    @Test
    void cuandoTipoExchangeInvalido_entoncesLanzaExcepcionYNoCrea() {
        ExchangeRequest request = new ExchangeRequest();
        request.setName("ex.malo");
        request.setType("headers-raro");

        assertThrows(IllegalArgumentException.class, () -> service.createExchange(request));
        verify(amqpAdmin, never()).declareExchange(any());
    }

    @Test
    void cuandoCrearBindingValido_entoncesDeclaraBinding() {
        BindingRequest request = new BindingRequest();
        request.setExchange("cmd.direct");
        request.setQueue("q.pedidos360.orders");
        request.setRoutingKey("orders.new");

        service.createBinding(request);

        verify(amqpAdmin, times(1)).declareBinding(any(Binding.class));
    }

    @Test
    void cuandoBindingSinCola_entoncesLanzaExcepcionYNoCrea() {
        BindingRequest request = new BindingRequest();
        request.setExchange("cmd.direct");
        request.setQueue(" ");

        assertThrows(IllegalArgumentException.class, () -> service.createBinding(request));
        verify(amqpAdmin, never()).declareBinding(any());
    }

    @Test
    void cuandoEliminarRecursoBase_entoncesRechazaYNoBorra() {
        assertThrows(IllegalStateException.class, () -> service.deleteQueue("q.cmd.email"));
        assertThrows(IllegalStateException.class, () -> service.deleteExchange("cmd.direct"));
        verify(amqpAdmin, never()).deleteQueue(any());
        verify(amqpAdmin, never()).deleteExchange(any());
    }
}
