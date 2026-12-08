package com.pedidos360.orders_service.config;

import org.springframework.amqp.core.Binding;
import org.springframework.amqp.core.BindingBuilder;
import org.springframework.amqp.core.DirectExchange;
import org.springframework.amqp.core.Queue;
import org.springframework.amqp.core.QueueBuilder;
import org.springframework.amqp.core.TopicExchange;
import org.springframework.amqp.support.converter.Jackson2JsonMessageConverter;
import org.springframework.amqp.support.converter.MessageConverter;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Productor de comandos RabbitMQ.
 * Además declara la topología con exactamente los mismos argumentos que ms-notify: la declaración es
 * idempotente y evita perder mensajes si orders arranca antes que notify.
 */
@Configuration
public class RabbitMQConfig {

    // Habilitar soporte JSON para que Orders envíe objetos que Notify pueda leer
    @Bean
    public MessageConverter jsonMessageConverter() {
        return new Jackson2JsonMessageConverter();
    }

    // Exchanges
    @Bean DirectExchange ordersCmdDirect() { return new DirectExchange("cmd.direct"); }
    @Bean TopicExchange ordersCmdTopic() { return new TopicExchange("cmd.topic"); }
    @Bean DirectExchange ordersCmdDeadDlx() { return new DirectExchange("cmd.dead.dlx"); }

    // DLQ
    @Bean Queue ordersEmailDlq() { return new Queue("q.cmd.email.dlq"); }
    @Bean Queue ordersKitchenDlq() { return new Queue("q.cmd.kitchen.dlq"); }
    @Bean Queue ordersInvoiceDlq() { return new Queue("q.cmd.invoice.dlq"); }

    // Colas principales con dead-letter hacia cmd.dead.dlx
    @Bean Queue ordersEmailQueue() {
        return QueueBuilder.durable("q.cmd.email").withArgument("x-dead-letter-exchange", "cmd.dead.dlx").withArgument("x-dead-letter-routing-key", "email.send").build();
    }
    @Bean Queue ordersKitchenQueue() {
        return QueueBuilder.durable("q.cmd.kitchen").withArgument("x-dead-letter-exchange", "cmd.dead.dlx").withArgument("x-dead-letter-routing-key", "kitchen.ticket").build();
    }
    @Bean Queue ordersInvoiceQueue() {
        return QueueBuilder.durable("q.cmd.invoice").withArgument("x-dead-letter-exchange", "cmd.dead.dlx").withArgument("x-dead-letter-routing-key", "invoice.gen").build();
    }

    // Bindings direct
    @Bean Binding ordersBindEmailDirect() { return BindingBuilder.bind(ordersEmailQueue()).to(ordersCmdDirect()).with("email.send"); }
    @Bean Binding ordersBindKitchenDirect() { return BindingBuilder.bind(ordersKitchenQueue()).to(ordersCmdDirect()).with("kitchen.ticket"); }
    @Bean Binding ordersBindInvoiceDirect() { return BindingBuilder.bind(ordersInvoiceQueue()).to(ordersCmdDirect()).with("invoice.gen"); }

    // Bindings topic
    @Bean Binding ordersBindEmailTopic() { return BindingBuilder.bind(ordersEmailQueue()).to(ordersCmdTopic()).with("email.*"); }
    @Bean Binding ordersBindKitchenTopic() { return BindingBuilder.bind(ordersKitchenQueue()).to(ordersCmdTopic()).with("kitchen.#"); }
    @Bean Binding ordersBindInvoiceTopic() { return BindingBuilder.bind(ordersInvoiceQueue()).to(ordersCmdTopic()).with("invoice.*"); }

    // Bindings de la DLX hacia las DLQ
    @Bean Binding ordersBindEmailDlx() { return BindingBuilder.bind(ordersEmailDlq()).to(ordersCmdDeadDlx()).with("email.send"); }
    @Bean Binding ordersBindKitchenDlx() { return BindingBuilder.bind(ordersKitchenDlq()).to(ordersCmdDeadDlx()).with("kitchen.ticket"); }
    @Bean Binding ordersBindInvoiceDlx() { return BindingBuilder.bind(ordersInvoiceDlq()).to(ordersCmdDeadDlx()).with("invoice.gen"); }
}
