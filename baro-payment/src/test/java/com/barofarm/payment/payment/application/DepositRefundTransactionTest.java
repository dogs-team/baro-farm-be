package com.barofarm.payment.payment.application;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.barofarm.payment.deposit.application.DepositService;
import com.barofarm.payment.deposit.domain.Deposit;
import com.barofarm.payment.deposit.infrastructure.DepositChargeRepositoryAdapter;
import com.barofarm.payment.deposit.infrastructure.DepositJpaRepository;
import com.barofarm.payment.deposit.infrastructure.DepositRepositoryAdapter;
import com.barofarm.payment.payment.domain.Payment;
import com.barofarm.payment.payment.infrastructure.PaymentJpaRepository;
import com.barofarm.payment.payment.infrastructure.PaymentOutboxEventJpaRepository;
import com.barofarm.payment.payment.infrastructure.PaymentOutboxEventRepositoryAdapter;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.domain.EntityScan;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

@DataJpaTest(properties = {"spring.jpa.hibernate.ddl-auto=create-drop", "spring.cloud.config.enabled=false",
    "spring.datasource.url=jdbc:h2:mem:deposit-refund;MODE=MySQL;DB_CLOSE_DELAY=-1",
    "spring.datasource.driver-class-name=org.h2.Driver",
    "spring.datasource.username=sa", "spring.datasource.password="})
@org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase(
    replace = org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase.Replace.NONE)
@ContextConfiguration(classes = DepositRefundTransactionTest.Config.class)
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class DepositRefundTransactionTest {
    @Configuration
    @EntityScan(basePackageClasses = {Payment.class, Deposit.class})
    @EnableJpaRepositories(basePackageClasses = {PaymentJpaRepository.class, DepositJpaRepository.class})
    @Import({RefundTransactionService.class, DepositService.class, DepositRepositoryAdapter.class,
        DepositChargeRepositoryAdapter.class, PaymentOutboxEventRepositoryAdapter.class})
    static class Config {
        @Bean
        ObjectMapper mapper() {
            return new ObjectMapper();
        }
    }
    @Autowired private RefundTransactionService refunds;
    @Autowired private PaymentJpaRepository payments;
    @Autowired private DepositJpaRepository deposits;
    @Autowired private PaymentOutboxEventJpaRepository outbox;
    @Autowired private PlatformTransactionManager manager;

    @Test
    void balancePaymentAndEventAreAtomicAndDuplicateSafe() {
        UUID user = UUID.randomUUID();
        UUID order = UUID.randomUUID();
        deposits.saveAndFlush(Deposit.of(user));
        payments.saveAndFlush(Payment.of(user, order, 1000L));
        long before = outbox.count();
        TransactionTemplate tx = new TransactionTemplate(manager);
        assertThrows(IllegalStateException.class, () -> tx.executeWithoutResult(status -> {
            refunds.prepare(order, true);
            throw new IllegalStateException("rollback deposit refund");
        }));
        assertEquals(0L, deposits.findByUserId(user).orElseThrow().getAmount());
        assertEquals("NONE", payments.findByOrderId(order).orElseThrow().getRefundState());
        assertEquals(before, outbox.count());
        refunds.prepare(order, true);
        refunds.prepare(order, true);
        assertEquals(1000L, deposits.findByUserId(user).orElseThrow().getAmount());
        assertEquals("SUCCEEDED", payments.findByOrderId(order).orElseThrow().getRefundState());
        assertEquals(before + 1, outbox.count());
    }

}
