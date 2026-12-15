package com.processing.e2e.tests;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.restassured.http.ContentType;
import io.restassured.response.Response;
import org.awaitility.core.ConditionTimeoutException;
import org.testng.annotations.BeforeClass;
import org.testng.asserts.SoftAssert;

import java.io.IOException;
import java.io.InputStream;
import java.math.BigDecimal;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static io.restassured.RestAssured.given;
import static org.awaitility.Awaitility.await;
import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertTrue;

/**
 * База E2E-сценариев СМП (практика 7): внешняя граница Gateway, три звена
 * проверки,
 * изоляция данных и наблюдение состояния системы.
 */
public abstract class E2eTestBase {

    protected static final String GATEWAY = setting("SMP_GATEWAY_URL", "http://localhost:8080");
    protected static final String NOTIFICATION_SERVICE = setting("SMP_NOTIFICATION_URL", "http://localhost:8097");
    protected static final String DB_URL = setting("SMP_DB_URL", "jdbc:postgresql://localhost:5432/smp_db");
    protected static final String DB_USER = setting("SMP_DB_USER", "smp_user");
    protected static final String DB_PASSWORD = setting("SMP_DB_PASSWORD", "smp_password");
    protected static final String RABBITMQ_CONTAINER = setting("SMP_RABBITMQ_CONTAINER", "smp-rabbitmq");

    private static final String BIN = "400000";
    private static final String CURRENCY = "643";
    private static final AtomicInteger SEQUENCE = new AtomicInteger(
            ThreadLocalRandom.current().nextInt(100_000, 900_000));

    protected static final ObjectMapper MAPPER = new ObjectMapper();

    @BeforeClass(alwaysRun = true)
    public void waitForStack() {
        await().atMost(90, TimeUnit.SECONDS)
                .pollInterval(2, TimeUnit.SECONDS)
                .ignoreExceptions()
                .until(() -> given().baseUri(GATEWAY).get("/health").statusCode() == 200);
    }

    protected String createCard(long dailyLimit, long monthlyLimit, long initialBalance) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("bin", BIN);
        body.put("cardholderName", uniqueCardholderName());
        body.put("currencyCode", CURRENCY);
        body.put("dailyLimit", dailyLimit);
        body.put("monthlyLimit", monthlyLimit);
        body.put("initialBalance", initialBalance);

        Response response = given()
                .baseUri(GATEWAY)
                .contentType(ContentType.JSON)
                .body(toJson(body))
                .when()
                .post("/api/cards");

        assertEquals(response.statusCode(), 201,
                "Подготовка данных: карта должна создаваться, ответ: " + response.asString());
        String pan = response.jsonPath().getString("pan");
        assertTrue(pan != null && pan.matches("\\d{16}"),
                "Подготовка данных: PAN должен быть 16 цифр, получен: " + pan);
        return pan;
    }

    protected Response authorize(String pan, String stan, String terminalId, String merchantId, long amount) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("mti", "0100");
        body.put("stan", stan);
        body.put("pan", pan);
        body.put("processingCode", "000000");
        body.put("amount", amount);
        body.put("currencyCode", CURRENCY);
        body.put("transmissionDateTime", Instant.now().toString());
        body.put("terminalId", terminalId);
        body.put("terminalType", "POS");
        body.put("merchantId", merchantId);
        body.put("mcc", "5411");
        body.put("acquirerId", "ACQ001");

        return given()
                .baseUri(GATEWAY)
                .contentType(ContentType.JSON)
                .body(toJson(body))
                .when()
                .post("/api/transactions");
    }

    protected Response rollback(String pan, String rrn, long amount) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("rrn", rrn);
        body.put("pan", pan);
        body.put("amount", amount);

        return given()
                .baseUri(GATEWAY)
                .contentType(ContentType.JSON)
                .body(toJson(body))
                .when()
                .post("/api/cards/{pan}/rollback", pan);
    }

    protected BigDecimal readAvailableBalance(SoftAssert soft, String pan, String context) {
        Response response = given()
                .baseUri(GATEWAY)
                .when()
                .get("/api/cards/{pan}", pan);
        if (response.statusCode() != 200) {
            soft.fail(context + ": GET /api/cards/" + pan + " вернул " + response.statusCode()
                    + ": " + response.asString());
            return null;
        }
        return new BigDecimal(response.jsonPath().getString("availableBalance"));
    }

    protected void assertAvailableBalance(SoftAssert soft, String pan, long expected, String context) {
        BigDecimal actual = readAvailableBalance(soft, pan, context);
        if (actual != null) {
            soft.assertTrue(actual.compareTo(BigDecimal.valueOf(expected)) == 0,
                    context + ": ожидался availableBalance=" + expected
                            + ", получен " + actual.toPlainString());
        }
    }

    protected Map<String, Object> findLoggedTransaction(String pan, String stan) {
        Response response = given()
                .baseUri(GATEWAY)
                .queryParam("pan", pan)
                .queryParam("limit", 500)
                .when()
                .get("/api/transactions/search");
        if (response.statusCode() != 200) {
            return null;
        }
        List<Map<String, Object>> transactions = response.jsonPath().getList("transactions");
        if (transactions == null) {
            return null;
        }
        for (Map<String, Object> transaction : transactions) {
            if (stan.equals(transaction.get("stan"))) {
                return transaction;
            }
        }
        return null;
    }

    protected void awaitLoggedTransaction(SoftAssert soft, String pan, String stan,
            String expectedStatus, String expectedReason, String context) {
        try {
            await().atMost(15, TimeUnit.SECONDS)
                    .pollDelay(Duration.ofMillis(200))
                    .pollInterval(Duration.ofMillis(300))
                    .ignoreExceptions()
                    .until(() -> findLoggedTransaction(pan, stan) != null);
            Map<String, Object> transaction = findLoggedTransaction(pan, stan);
            if (transaction == null) {
                soft.fail(context + ": запись stan=" + stan + " не найдена у логгера");
                return;
            }
            soft.assertEquals(transaction.get("status"), expectedStatus,
                    context + ": статус записи у логгера");
            if (expectedReason != null) {
                soft.assertEquals(transaction.get("declineReason"), expectedReason,
                        context + ": declineReason записи у логгера");
            }
        } catch (ConditionTimeoutException exception) {
            soft.fail(context + ": запись о транзакции stan=" + stan
                    + " не появилась у логгера за 15 секунд");
        }
    }

    protected void awaitNoLoggedTransaction(SoftAssert soft, String pan, String stan, String context) {
        try {
            await().during(Duration.ofSeconds(2))
                    .atMost(Duration.ofSeconds(3))
                    .pollInterval(Duration.ofMillis(300))
                    .ignoreExceptions()
                    .until(() -> findLoggedTransaction(pan, stan) == null);
        } catch (ConditionTimeoutException exception) {
            soft.fail(context + ": транзакция stan=" + stan
                    + " найдена у логгера, хотя публикация в RabbitMQ не выполнялась");
        }
    }

    protected boolean notificationExists(String pan, String rrn, String eventType) {
        Response response = given()
                .baseUri(NOTIFICATION_SERVICE)
                .queryParam("size", 500)
                .when()
                .get("/api/notifications");
        if (response.statusCode() != 200) {
            return false;
        }
        List<Map<String, Object>> content = response.jsonPath().getList("content");
        if (content == null) {
            return false;
        }
        for (Map<String, Object> notification : content) {
            if (!eventType.equals(notification.get("eventType"))) {
                continue;
            }
            Object payload = notification.get("payload");
            if (payload == null) {
                continue;
            }
            String payloadText = payload.toString();
            if (payloadText.contains(pan) && (rrn == null || payloadText.contains(rrn))) {
                return true;
            }
        }
        return false;
    }

    protected void awaitNotification(SoftAssert soft, String pan, String rrn,
            String eventType, String context) {
        try {
            await().atMost(15, TimeUnit.SECONDS)
                    .pollInterval(Duration.ofMillis(500))
                    .ignoreExceptions()
                    .until(() -> notificationExists(pan, rrn, eventType));
        } catch (ConditionTimeoutException exception) {
            soft.fail(context + ": уведомление " + eventType + " для pan=" + pan
                    + (rrn == null ? "" : ", rrn=" + rrn) + " не появилось");
        }
    }

    protected long reservationCount(String pan) {
        return queryLong("SELECT COUNT(*) FROM reservations WHERE pan = ?", pan);
    }

    protected long reservationCount(String pan, String status) {
        return queryLong("SELECT COUNT(*) FROM reservations WHERE pan = ? AND status = ?", pan, status);
    }

    protected String reservationStatus(String pan) {
        return queryString("SELECT status FROM reservations WHERE pan = ? "
                + "ORDER BY created_at DESC LIMIT 1", pan);
    }

    protected String reservationRrn(String pan) {
        return queryString("SELECT rrn FROM reservations WHERE pan = ? "
                + "ORDER BY created_at DESC LIMIT 1", pan);
    }

    protected BigDecimal reservationAmount(String pan) {
        return queryDecimal("SELECT COALESCE(SUM(reservation_amount), 0) FROM reservations WHERE pan = ?", pan);
    }

    protected long rollbackCount(String pan, String rrn) {
        return queryLong("SELECT COUNT(*) FROM reservation_rollbacks WHERE pan = ? AND rrn = ?", pan, rrn);
    }

    protected BigDecimal rollbackAmount(String pan, String rrn) {
        return queryDecimal("SELECT COALESCE(SUM(rollback_amount), 0) "
                + "FROM reservation_rollbacks WHERE pan = ? AND rrn = ?", pan, rrn);
    }

    protected long limitUsageRows(String pan) {
        return queryLong("SELECT COUNT(*) FROM limit_usage WHERE pan = ?", pan);
    }

    protected BigDecimal limitUsageDaily(String pan) {
        return queryDecimal("SELECT COALESCE(SUM(daily_amount), 0) FROM limit_usage WHERE pan = ?", pan);
    }

    protected BigDecimal limitUsageMonthly(String pan) {
        return queryDecimal("SELECT COALESCE(SUM(monthly_amount), 0) FROM limit_usage WHERE pan = ?", pan);
    }

    protected void stopContainer(String containerName) {
        runDocker("stop", containerName);
        await().atMost(30, TimeUnit.SECONDS)
                .pollInterval(Duration.ofMillis(500))
                .ignoreExceptions()
                .until(() -> !"true".equalsIgnoreCase(dockerInspect(containerName, "{{.State.Running}}").trim()));
    }

    protected void startContainerAndWaitHealthy(String containerName) {
        runDocker("start", containerName);
        await().atMost(90, TimeUnit.SECONDS)
                .pollInterval(Duration.ofMillis(500))
                .ignoreExceptions()
                .until(E2eTestBase::isRabbitPortOpen);
    }

    protected static String uniqueStan() {
        return String.format("%06d", SEQUENCE.getAndIncrement() % 1_000_000);
    }

    protected static String uniqueTerminalId() {
        return String.format("T%07d", SEQUENCE.getAndIncrement() % 10_000_000);
    }

    protected static String uniqueMerchantId() {
        return String.format("MERCH%010d", SEQUENCE.getAndIncrement() % 10_000_000_000L);
    }

    protected static String uniqueCardholderName() {
        StringBuilder holder = new StringBuilder("TEST USER ");
        for (int i = 0; i < 8; i++) {
            holder.append((char) ('A' + ThreadLocalRandom.current().nextInt(26)));
        }
        return holder.toString();
    }

    protected static String toJson(Object body) {
        try {
            return MAPPER.writeValueAsString(body);
        } catch (JsonProcessingException exception) {
            throw new IllegalArgumentException("Не удалось сериализовать тело запроса", exception);
        }
    }

    private String dockerInspect(String containerName, String format) {
        return runDocker("inspect", "-f", format, containerName);
    }

    private String runDocker(String... arguments) {
        List<String> command = new ArrayList<>();
        command.add("docker");
        Collections.addAll(command, arguments);
        ProcessBuilder processBuilder = new ProcessBuilder(command);
        processBuilder.redirectErrorStream(true);
        try {
            Process process = processBuilder.start();
            String output;
            try (InputStream stream = process.getInputStream()) {
                output = new String(stream.readAllBytes(), StandardCharsets.UTF_8);
            }
            int exitCode = process.waitFor();
            if (exitCode != 0) {
                throw new IllegalStateException("Команда docker " + String.join(" ", arguments)
                        + " завершилась с кодом " + exitCode + ": " + output);
            }
            return output;
        } catch (IOException exception) {
            throw new IllegalStateException("Не удалось выполнить docker " + String.join(" ", arguments),
                    exception);
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Выполнение docker " + String.join(" ", arguments)
                    + " было прервано", exception);
        }
    }

    private static boolean isRabbitPortOpen() {
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress("localhost", 5672), 1000);
            return true;
        } catch (IOException exception) {
            return false;
        }
    }

    private long queryLong(String sql, String... parameters) {
        try (Connection connection = connect();
                PreparedStatement statement = connection.prepareStatement(sql)) {
            bind(statement, parameters);
            try (ResultSet resultSet = statement.executeQuery()) {
                resultSet.next();
                return resultSet.getLong(1);
            }
        } catch (SQLException exception) {
            throw new IllegalStateException("Ошибка запроса к БД: " + sql, exception);
        }
    }

    private String queryString(String sql, String... parameters) {
        try (Connection connection = connect();
                PreparedStatement statement = connection.prepareStatement(sql)) {
            bind(statement, parameters);
            try (ResultSet resultSet = statement.executeQuery()) {
                if (!resultSet.next()) {
                    return null;
                }
                return resultSet.getString(1);
            }
        } catch (SQLException exception) {
            throw new IllegalStateException("Ошибка запроса к БД: " + sql, exception);
        }
    }

    private BigDecimal queryDecimal(String sql, String... parameters) {
        try (Connection connection = connect();
                PreparedStatement statement = connection.prepareStatement(sql)) {
            bind(statement, parameters);
            try (ResultSet resultSet = statement.executeQuery()) {
                resultSet.next();
                BigDecimal value = resultSet.getBigDecimal(1);
                return value != null ? value : BigDecimal.ZERO;
            }
        } catch (SQLException exception) {
            throw new IllegalStateException("Ошибка запроса к БД: " + sql, exception);
        }
    }

    private static void bind(PreparedStatement statement, String... parameters) throws SQLException {
        for (int i = 0; i < parameters.length; i++) {
            statement.setString(i + 1, parameters[i]);
        }
    }

    private static Connection connect() throws SQLException {
        return DriverManager.getConnection(DB_URL, DB_USER, DB_PASSWORD);
    }

    private static String setting(String environmentVariable, String defaultValue) {
        String propertyName = environmentVariable.toLowerCase().replace('_', '.');
        String property = System.getProperty(propertyName);
        if (property != null && !property.isBlank()) {
            return property;
        }
        String environmentValue = System.getenv(environmentVariable);
        return environmentValue != null && !environmentValue.isBlank() ? environmentValue : defaultValue;
    }
}
