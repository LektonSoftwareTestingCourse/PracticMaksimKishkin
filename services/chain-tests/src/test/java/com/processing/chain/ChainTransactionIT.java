package com.processing.chain;

import io.restassured.RestAssured;
import io.restassured.http.ContentType;
import io.restassured.response.Response;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static java.util.concurrent.TimeUnit.MILLISECONDS;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

class ChainTransactionIT {

    private static final String SWITCH_URL = System.getProperty("smp.switch.url", "http://localhost:8082");
    private static final String CMS_URL = System.getProperty("smp.cms.url", "http://localhost:8081");
    private static final String DB_URL =
            System.getProperty("smp.db.url", "jdbc:postgresql://localhost:5432/smp_db");
    private static final String DB_USER = System.getProperty("smp.db.user", "smp_user");
    private static final String DB_PASSWORD = System.getProperty("smp.db.password", "smp_password");

    private static final boolean MANAGE_COMPOSE =
            Boolean.parseBoolean(System.getProperty("smp.compose.manage", "true"));
    private static final boolean BUILD_COMPOSE =
            Boolean.parseBoolean(System.getProperty("smp.compose.build", "false"));

    private static final BigDecimal AMOUNT = new BigDecimal("1000");

    private String createdPan;
    private String createdStan;

    @BeforeAll
    static void startStack() throws IOException, InterruptedException {
        if (MANAGE_COMPOSE) {
            if (BUILD_COMPOSE) {
                runCompose("build");
            }
            runCompose("up", "-d");
        }
        waitForStack();
    }

    @AfterAll
    static void stopStack() throws IOException, InterruptedException {
        if (MANAGE_COMPOSE) {
            runCompose("down", "-v");
        }
    }

    @AfterEach
    void cleanUpOwnData() {
        if (createdPan == null) {
            return;
        }
        execute("DELETE FROM reservations WHERE pan = ?", createdPan);
        execute("DELETE FROM limit_usage WHERE pan = ?", createdPan);
        execute("DELETE FROM cards WHERE pan = ?", createdPan);
        if (createdStan != null) {
            execute("DELETE FROM transactions WHERE stan = ?", createdStan);
        }
    }

    @Test
    void shouldAuthorizeTransactionAndPropagateTracesAcrossServices() {
        // Arrange
        createdPan = createCard();
        createdStan = uniqueStan();
        Instant transmissionDateTime = Instant.now();

        // Act
        Response response = RestAssured.given()
                .baseUri(SWITCH_URL)
                .contentType(ContentType.JSON)
                .body(authorizationRequest(createdStan, createdPan, transmissionDateTime))
                .when()
                .post("/api/internal/route");

        // Assert 1: синхронный ответ APPROVED
        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.jsonPath().getString("status")).isEqualTo("APPROVED");
        String createdRrn = response.jsonPath().getString("rrn");
        assertThat(createdRrn).isNotBlank();

        // Assert 2: асинхронный след в БД Transaction Logger (через брокер)
        await().atMost(15, SECONDS).pollInterval(500, MILLISECONDS).ignoreExceptions().untilAsserted(() ->
                assertThat(countBy("SELECT count(*) FROM transactions WHERE stan = ?", createdStan))
                        .isEqualTo(1));

        // Assert 3: лимит в БД Authorization изменился на сумму транзакции
        BigDecimal dailyAmount = queryDecimal(
                createdPan);
        assertThat(dailyAmount).isGreaterThanOrEqualTo(AMOUNT);

        // Assert 4: резерв в БД Card Management создан
        assertThat(countBy("SELECT count(*) FROM reservations WHERE rrn = ?", createdRrn))
                .isGreaterThanOrEqualTo(1);
    }

    private static Map<String, Object> authorizationRequest(String stan, String pan, Instant transmissionDateTime) {
        Map<String, Object> request = new HashMap<>();
        request.put("mti", "0100");
        request.put("stan", stan);
        request.put("pan", pan);
        request.put("processingCode", "000000");
        request.put("amount", AMOUNT);
        request.put("currencyCode", "643");
        request.put("transmissionDateTime", transmissionDateTime.toString());
        request.put("terminalId", "TERM0001");
        request.put("terminalType", "POS");
        request.put("merchantId", "MERCH0000000002");
        request.put("mcc", "5045");
        request.put("acquirerId", "ACQ002");
        request.put("issuerId", "ISS001");
        return request;
    }

    private static String createCard() {
        Map<String, Object> body = new HashMap<>();
        body.put("bin", "400000");
        body.put("cardholderName", "CHAIN TEST");
        body.put("currencyCode", "643");
        body.put("dailyLimit", new BigDecimal("15000000"));
        body.put("monthlyLimit", new BigDecimal("300000000"));
        body.put("initialBalance", new BigDecimal("100000000"));

        Response response = RestAssured.given()
                .baseUri(CMS_URL)
                .contentType(ContentType.JSON)
                .body(body)
                .when()
                .post("/api/cards");

        assertThat(response.statusCode()).isEqualTo(201);
        String pan = response.jsonPath().getString("pan");
        assertThat(pan).hasSize(16);
        return pan;
    }

    private static void waitForStack() {
        await().atMost(180, SECONDS).pollInterval(3, SECONDS).ignoreExceptions().until(() ->
                isHealthy(SWITCH_URL) && isHealthy(CMS_URL));
    }

    private static boolean isHealthy(String baseUrl) {
        return RestAssured.given().baseUri(baseUrl).when().get("/health").getStatusCode() == 200;
    }

    private static long countBy(String sql, String parameter) {
        try (Connection connection = connect();
             PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, parameter);
            try (ResultSet resultSet = statement.executeQuery()) {
                resultSet.next();
                return resultSet.getLong(1);
            }
        } catch (SQLException exception) {
            throw new IllegalStateException("Query failed: " + sql, exception);
        }
    }

    private static BigDecimal queryDecimal(String parameter) {
        try (Connection connection = connect();
             PreparedStatement statement = connection.prepareStatement("SELECT daily_amount FROM limit_usage "
                     + "WHERE pan = ? ORDER BY usage_date DESC LIMIT 1")) {
            statement.setString(1, parameter);
            try (ResultSet resultSet = statement.executeQuery()) {
                if (!resultSet.next()) {
                    throw new IllegalStateException("No rows returned: " + "SELECT daily_amount FROM limit_usage "
                            + "WHERE pan = ? ORDER BY usage_date DESC LIMIT 1");
                }
                return resultSet.getBigDecimal(1);
            }
        } catch (SQLException exception) {
            throw new IllegalStateException("Query failed: " + "SELECT daily_amount FROM limit_usage "
                    + "WHERE pan = ? ORDER BY usage_date DESC LIMIT 1", exception);
        }
    }

    private static void execute(String sql, String parameter) {
        try (Connection connection = connect();
             PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, parameter);
            statement.executeUpdate();
        } catch (SQLException exception) {
            throw new IllegalStateException("Cleanup failed: " + sql, exception);
        }
    }

    private static Connection connect() throws SQLException {
        return DriverManager.getConnection(DB_URL, DB_USER, DB_PASSWORD);
    }

    private static String uniqueStan() {
        return String.format("%06d", System.currentTimeMillis() % 1_000_000L);
    }

    private static void runCompose(String... arguments) throws IOException, InterruptedException {
        List<String> command = new ArrayList<>();
        command.add("docker");
        command.add("compose");
        Collections.addAll(command, arguments);
        ProcessBuilder builder = new ProcessBuilder(command)
                .directory(repositoryRoot().toFile())
                .inheritIO();
        int exitCode = builder.start().waitFor();
        if (exitCode != 0) {
            throw new IllegalStateException(
                    "docker compose " + String.join(" ", arguments) + " failed: " + exitCode);
        }
    }

    private static Path repositoryRoot() {
        Path directory = Path.of("").toAbsolutePath();
        while (directory != null && !Files.exists(directory.resolve("docker-compose.yaml"))) {
            directory = directory.getParent();
        }
        if (directory == null) {
            throw new IllegalStateException("docker-compose.yaml not found in parent directories");
        }
        return directory;
    }
}
