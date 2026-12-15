package com.processing.e2e.tests;

import io.restassured.response.Response;
import org.testng.annotations.Test;
import org.testng.asserts.SoftAssert;

import java.math.BigDecimal;
import java.util.Map;

import static org.testng.Assert.assertNotNull;

/**
 * Пять обязательных E2E-сценариев практики 7.
 * Каждый сценарий проходит через Gateway и проверяет три звена:
 * 1) ответ внешней границы, 2) состояние данных, 3) асинхронный след.
 */
public class SmpE2eScenariosTest extends E2eTestBase {

    @Test(priority = 1, description = "SC-001: покупка APPROVED — ответ 00, списание, запись у логгера")
    public void sc001PurchaseApproved() {
        long initialBalance = 100_000L;
        long dailyLimit = 500_000L;
        long monthlyLimit = 5_000_000L;
        long amount = 30_000L;

        SoftAssert soft = new SoftAssert();
        String pan = createCard(dailyLimit, monthlyLimit, initialBalance);
        String stan = uniqueStan();
        Response response = authorize(pan, stan, uniqueTerminalId(), uniqueMerchantId(), amount);

        // Звено 1: ответ внешней границы
        soft.assertEquals(response.statusCode(), 200, "SC-001: HTTP-статус ответа Gateway");
        soft.assertEquals(response.jsonPath().getString("status"), "APPROVED", "SC-001: статус ответа");
        soft.assertEquals(response.jsonPath().getString("responseCode"), "00", "SC-001: responseCode ответа");
        String rrn = response.jsonPath().getString("rrn");
        String authCode = response.jsonPath().getString("authCode");
        soft.assertTrue(rrn != null && rrn.matches("\\d{12}"),
                "SC-001: rrn должен быть 12 цифр, получен: " + rrn);
        soft.assertTrue(authCode != null && authCode.matches("[A-Z0-9]{6}"),
                "SC-001: authCode должен быть 6 символов, получен: " + authCode);

        // Звено 2: состояние данных
        assertAvailableBalance(soft, pan, initialBalance - amount, "SC-001");
        soft.assertEquals(reservationCount(pan, "RESERVED"), 1L,
                "SC-001: должен существовать один резерв в статусе RESERVED");
        soft.assertTrue(reservationAmount(pan).compareTo(BigDecimal.valueOf(amount)) == 0,
                "SC-001: сумма резерва должна быть " + amount + ", получена " + reservationAmount(pan));
        soft.assertTrue(limitUsageDaily(pan).compareTo(BigDecimal.valueOf(amount)) == 0,
                "SC-001: limit_usage.daily_amount должен быть " + amount
                        + ", получен " + limitUsageDaily(pan));
        soft.assertTrue(limitUsageMonthly(pan).compareTo(BigDecimal.valueOf(amount)) == 0,
                "SC-001: limit_usage.monthly_amount должен быть " + amount
                        + ", получен " + limitUsageMonthly(pan));

        // Звено 3: асинхронный след
        awaitLoggedTransaction(soft, pan, stan, "APPROVED", null, "SC-001");
        Map<String, Object> logged = findLoggedTransaction(pan, stan);
        if (logged != null && rrn != null) {
            soft.assertEquals(logged.get("rrn"), rrn, "SC-001: rrn в записи логгера");
        }
        awaitNotification(soft, pan, rrn, "CardServiceReserveEvent", "SC-001");

        soft.assertAll();
    }

    @Test(priority = 2, description = "SC-002: отказ 51 — недостаточно средств, побочных эффектов нет")
    public void sc002DeclineInsufficientFunds() {
        long balance = 10_000L;
        long amount = 20_000L;

        SoftAssert soft = new SoftAssert();
        String pan = createCard(500_000L, 5_000_000L, balance);
        String stan = uniqueStan();
        Response response = authorize(pan, stan, uniqueTerminalId(), uniqueMerchantId(), amount);

        // Звено 1: ответ внешней границы
        soft.assertEquals(response.statusCode(), 200, "SC-002: HTTP-статус ответа Gateway");
        soft.assertEquals(response.jsonPath().getString("status"), "DECLINED", "SC-002: статус ответа");
        soft.assertEquals(response.jsonPath().getString("responseCode"), "51", "SC-002: responseCode ответа");
        soft.assertEquals(response.jsonPath().getString("declineReason"), "INSUFFICIENT_FUNDS",
                "SC-002: declineReason ответа");
        soft.assertNull(response.jsonPath().getString("rrn"), "SC-002: rrn при отказе должен быть null");
        soft.assertNull(response.jsonPath().getString("authCode"), "SC-002: authCode при отказе должен быть null");

        // Звено 2: состояние данных
        assertAvailableBalance(soft, pan, balance, "SC-002");
        soft.assertEquals(reservationCount(pan), 0L, "SC-002: резерв не должен создаваться");
        soft.assertEquals(limitUsageRows(pan), 0L, "SC-002: запись limit_usage не должна создаваться");
        soft.assertTrue(limitUsageDaily(pan).compareTo(BigDecimal.ZERO) == 0,
                "SC-002: limit_usage.daily_amount не должен меняться, получен " + limitUsageDaily(pan));

        // Звено 3: асинхронный след
        awaitLoggedTransaction(soft, pan, stan, "DECLINED", "INSUFFICIENT_FUNDS", "SC-002");

        soft.assertAll();
    }

    @Test(priority = 3, description = "SC-003: отказ 61 — превышен лимит, баланс и счётчики не изменились")
    public void sc003DeclineExceedsLimit() {
        long balance = 500_000L;
        long dailyLimit = 100_000L;
        long monthlyLimit = 5_000_000L;
        long amount = 150_000L;

        SoftAssert soft = new SoftAssert();
        String pan = createCard(dailyLimit, monthlyLimit, balance);
        String stan = uniqueStan();
        Response response = authorize(pan, stan, uniqueTerminalId(), uniqueMerchantId(), amount);

        // Звено 1: ответ внешней границы
        soft.assertEquals(response.statusCode(), 200, "SC-003: HTTP-статус ответа Gateway");
        soft.assertEquals(response.jsonPath().getString("status"), "DECLINED", "SC-003: статус ответа");
        soft.assertEquals(response.jsonPath().getString("responseCode"), "61", "SC-003: responseCode ответа");
        soft.assertEquals(response.jsonPath().getString("declineReason"), "EXCEEDS_AMOUNT_LIMIT",
                "SC-003: declineReason ответа");
        soft.assertNull(response.jsonPath().getString("rrn"), "SC-003: rrn при отказе должен быть null");
        soft.assertNull(response.jsonPath().getString("authCode"), "SC-003: authCode при отказе должен быть null");

        // Звено 2: состояние данных
        assertAvailableBalance(soft, pan, balance, "SC-003");
        soft.assertEquals(reservationCount(pan), 0L, "SC-003: резерв не должен создаваться");
        soft.assertEquals(limitUsageRows(pan), 0L, "SC-003: запись limit_usage не должна создаваться");
        soft.assertTrue(limitUsageDaily(pan).compareTo(BigDecimal.ZERO) == 0,
                "SC-003: limit_usage.daily_amount не должен меняться, получен " + limitUsageDaily(pan));
        soft.assertTrue(limitUsageMonthly(pan).compareTo(BigDecimal.ZERO) == 0,
                "SC-003: limit_usage.monthly_amount не должен меняться, получен " + limitUsageMonthly(pan));

        // Звено 3: асинхронный след
        awaitLoggedTransaction(soft, pan, stan, "DECLINED", "EXCEEDS_AMOUNT_LIMIT", "SC-003");

        soft.assertAll();
    }

    @Test(priority = 4, description = "SC-004: возврат — баланс восстановлен, повтор по rrn деньги не возвращает")
    public void sc004RollbackIsIdempotent() {
        long initialBalance = 100_000L;
        long amount = 30_000L;

        SoftAssert soft = new SoftAssert();
        String pan = createCard(500_000L, 5_000_000L, initialBalance);
        String stan = uniqueStan();
        Response authorization = authorize(pan, stan, uniqueTerminalId(), uniqueMerchantId(), amount);

        soft.assertEquals(authorization.statusCode(), 200, "SC-004: HTTP-статус авторизации");
        soft.assertEquals(authorization.jsonPath().getString("status"), "APPROVED",
                "SC-004: предварительная покупка должна быть APPROVED");
        String rrn = authorization.jsonPath().getString("rrn");
        assertNotNull(rrn, "SC-004: rrn должен быть заполнен после APPROVED");
        assertAvailableBalance(soft, pan, initialBalance - amount, "SC-004 после покупки");

        // Первый возврат
        Response firstRollback = rollback(pan, rrn, amount);
        soft.assertEquals(firstRollback.statusCode(), 200, "SC-004: первый возврат должен вернуть 200");
        if (firstRollback.statusCode() == 200) {
            BigDecimal returnedBalance = new BigDecimal(firstRollback.jsonPath().getString("availableBalance"));
            soft.assertTrue(returnedBalance.compareTo(BigDecimal.valueOf(initialBalance)) == 0,
                    "SC-004: ответ возврата должен содержать восстановленный баланс "
                            + initialBalance + ", получен " + returnedBalance.toPlainString());
        }
        assertAvailableBalance(soft, pan, initialBalance, "SC-004 после возврата");
        soft.assertEquals(reservationStatus(pan), "ROLLED_BACK",
                "SC-004: резерв должен перейти в статус ROLLED_BACK");
        soft.assertEquals(rollbackCount(pan, rrn), 1L,
                "SC-004: должен быть создан один возврат по rrn");
        soft.assertTrue(rollbackAmount(pan, rrn).compareTo(BigDecimal.valueOf(amount)) == 0,
                "SC-004: сумма возврата должна быть " + amount + ", получена " + rollbackAmount(pan, rrn));

        // Повторный возврат по тому же rrn
        Response secondRollback = rollback(pan, rrn, amount);
        soft.assertEquals(secondRollback.statusCode(), 409,
                "SC-004: повторный возврат по тому же rrn должен быть отклонён с кодом 409, получен "
                        + secondRollback.statusCode());
        assertAvailableBalance(soft, pan, initialBalance, "SC-004 после повторного возврата");
        soft.assertEquals(rollbackCount(pan, rrn), 1L,
                "SC-004: повторный возврат не должен создавать вторую запись возврата");

        // Звено 3: асинхронный след
        awaitLoggedTransaction(soft, pan, stan, "APPROVED", null, "SC-004");
        awaitNotification(soft, pan, rrn, "CardServiceRollbackEvent", "SC-004");

        soft.assertAll();
    }

    @Test(priority = 5, description = "SC-005: отказ публикации в RabbitMQ — ответ 96 и откат резерва")
    public void sc005PublishFailureReturns96AndRollsBackReservation() {
        long initialBalance = 100_000L;
        long amount = 30_000L;

        SoftAssert soft = new SoftAssert();
        String pan = createCard(500_000L, 5_000_000L, initialBalance);
        String stan = uniqueStan();
        String terminalId = uniqueTerminalId();
        String merchantId = uniqueMerchantId();

        stopContainer(RABBITMQ_CONTAINER);
        try {
            Response response = authorize(pan, stan, terminalId, merchantId, amount);

            // Звено 1: ответ внешней границы
            soft.assertEquals(response.statusCode(), 200, "SC-005: HTTP-статус ответа Gateway");
            soft.assertEquals(response.jsonPath().getString("status"), "DECLINED",
                    "SC-005: статус ответа при отказе публикации");
            soft.assertEquals(response.jsonPath().getString("responseCode"), "96",
                    "SC-005: responseCode при отказе публикации");
            soft.assertNull(response.jsonPath().getString("rrn"),
                    "SC-005: при отказе публикации rrn должен быть null");
            soft.assertNull(response.jsonPath().getString("authCode"),
                    "SC-005: при отказе публикации authCode должен быть null");

            // Звено 2: состояние данных
            assertAvailableBalance(soft, pan, initialBalance, "SC-005");
            String rrn = reservationRrn(pan);
            soft.assertNotNull(rrn, "SC-005: резервная запись должна существовать");
            if (rrn != null) {
                soft.assertEquals(reservationStatus(pan), "ROLLED_BACK",
                        "SC-005: резерв должен быть откатан");
                soft.assertEquals(rollbackCount(pan, rrn), 1L,
                        "SC-005: должен быть создан один возврат резерва");
                soft.assertTrue(rollbackAmount(pan, rrn).compareTo(BigDecimal.valueOf(amount)) == 0,
                        "SC-005: сумма возврата резерва должна быть " + amount
                                + ", получена " + rollbackAmount(pan, rrn));
            }
        } finally {
            startContainerAndWaitHealthy(RABBITMQ_CONTAINER);
        }

        // Звено 3: асинхронный след — записи у логгера быть не должно
        awaitNoLoggedTransaction(soft, pan, stan, "SC-005");

        soft.assertAll();
    }
}
