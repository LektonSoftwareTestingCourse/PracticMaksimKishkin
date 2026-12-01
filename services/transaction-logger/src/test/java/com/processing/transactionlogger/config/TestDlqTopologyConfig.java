package com.processing.transactionlogger.config;

import org.springframework.amqp.core.Binding;
import org.springframework.amqp.core.BindingBuilder;
import org.springframework.amqp.core.DirectExchange;
import org.springframework.amqp.core.Queue;
import org.springframework.amqp.core.QueueBuilder;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;

@TestConfiguration
public class TestDlqTopologyConfig {

    public static final String DLX_EXCHANGE = "smp.transactions.dlx";
    public static final String DLQ_QUEUE = "transaction-log-dlq";
    public static final String DLQ_ROUTING_KEY = "transaction-log";
    public static final int DLQ_TTL_MS = 60_000;

    @Bean
    public DirectExchange smpTransactionsDlx() {
        return new DirectExchange(DLX_EXCHANGE, true, false);
    }

    @Bean
    public Queue transactionLogDlq() {
        return QueueBuilder.durable(DLQ_QUEUE)
                .ttl(DLQ_TTL_MS)
                .build();
    }

    @Bean
    public Binding dlqBinding(
            DirectExchange smpTransactionsDlx,
            Queue transactionLogDlq) {
        return BindingBuilder.bind(transactionLogDlq)
                .to(smpTransactionsDlx)
                .with(DLQ_ROUTING_KEY);
    }
}
