package com.processing.api;

import com.processing.api.support.Api;
import com.processing.api.support.ApiTest;
import com.processing.api.support.Data;
import io.restassured.response.Response;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.YearMonth;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.Map;

import static com.processing.api.support.Api.gateway;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.greaterThanOrEqualTo;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.matchesPattern;
import static org.hamcrest.Matchers.notNullValue;
import static org.hamcrest.Matchers.oneOf;

// Проверки исходного контракта. Запускаются отдельно; красные результаты сохраняются в отчёт, не скрываются @Disabled.
@Tag("contract-defect")
class ContractDefectsTest extends ApiTest {
    @ParameterizedTest
    @CsvSource({"delay,int", "fail,boolean"})
    void shouldExplainInvalidBinQueryType(String field, String type) {
        // Given: требование практики — диагностика поля и нарушенного правила.
        RequestSpecification request = given().spec(Api.BINS).queryParam(field, "wrong");

        // When
        Response response = request.get("/api/bin/400000");

        // Then
        response.then().statusCode(400).body("message", containsString(field))
                .body("message", containsString(type));
    }

    @Test
    void shouldStartTerminalThroughDocumentedAsyncEndpoint() {
        // Given: docs/api/openapi.yaml, startTerminalSimulator.
        Map<String, Object> request = Map.of("count", 1, "scenario", "normal");

        // When
        Response response = gateway().body(request).post("/api/simulator/terminal/start");

        // Then
        try {
            response.then().statusCode(202).body("status", equalTo("RUNNING"), "runId",
                    matchesPattern("[0-9a-fA-F]{8}(-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}"));
        } finally {
            gateway().post("/api/simulator/terminal/stop").then().statusCode(200);
        }
    }

    @Test
    void shouldReturnDocumentedTerminalCounters() {
        // Given: docs/api/openapi.yaml, getTerminalSimulatorStatus.
        gateway().post("/api/simulator/terminal/stop").then().statusCode(200);

        // When
        Response response = gateway().get("/api/simulator/terminal/status");

        // Then
        response.then().statusCode(200).body("status", oneOf("RUNNING", "FINISHED", "STOPPED"),
                "processed", greaterThanOrEqualTo(0), "approved", greaterThanOrEqualTo(0),
                "declined", greaterThanOrEqualTo(0));
    }

    @ParameterizedTest
    @ValueSource(longs = {2147483648L, Long.MAX_VALUE})
    void shouldAcceptCardOffsetBeyondIntegerRange(long offset) {
        // Given: CardController объявляет @NotNegative Long offset без верхнего ограничения int.
        String bin = ownBin();
        createCard(Data.changed(Data.card(), "bin", bin));

        // When
        Response response = gateway().queryParam("bin", bin).queryParam("offset", offset).get("/api/cards");

        // Then
        response.then().statusCode(200).body("total", equalTo(1), "cards", hasSize(0));
    }

    @Test
    void shouldCheckLimitsBeforeBalanceAsSpecified() {
        // Given: tz/04, строгий порядок проверок — лимиты раньше баланса.
        String pan = createCard().path("pan");
        Map<String, Object> request = Data.changed(Data.payment(pan), "amount", 1001);

        // When
        Response response = given().spec(Api.AUTH).body(request).post("/api/internal/authorize");

        // Then
        balance(pan, 1000);
        response.then().body("responseCode", equalTo("61")).statusCode(400)
                .body("declineReason", equalTo("EXCEEDS_AMOUNT_LIMIT"));
    }

    @ParameterizedTest
    @CsvSource({"1000,0", "100,1"})
    void shouldRestoreLimitAfterAuthorizationRollback(int monthlyLimit, int nextDay) {
        // Given: tz/04-authorization.md, reversal снимает сумму из limit_usage.
        Map<String, Object> card = Data.changed(Data.card(), "dailyLimit", 100);
        card.put("monthlyLimit", monthlyLimit);
        String pan = createCard(card).path("pan");
        Instant firstDay = YearMonth.now(ZoneOffset.UTC).atDay(1).atStartOfDay(ZoneOffset.UTC).toInstant();
        Map<String, Object> first = Data.changed(Data.payment(pan), "transmissionDateTime", firstDay.toString());
        String rrn = given().spec(Api.AUTH).body(first).post("/api/internal/authorize")
                .then().statusCode(200).body("responseCode", equalTo("00")).extract().path("rrn");
        balance(pan, 900);

        // When
        given().spec(Api.AUTH).body(Map.of("pan", pan, "amount", 100, "rrn", rrn))
                .post("/api/internal/rollback").then().statusCode(200).body("responseCode", equalTo("00"));
        balance(pan, 1000);
        Map<String, Object> second = Data.changed(Data.payment(pan), "transmissionDateTime",
                firstDay.plus(nextDay, ChronoUnit.DAYS).toString());
        Response response = given().spec(Api.AUTH).body(second).post("/api/internal/authorize");

        // Then: первая строка изолирует дневной лимит, вторая — месячный на другом дне.
        response.then().body("responseCode", equalTo("00")).statusCode(200);
        balance(pan, 900);
    }

    @Test
    void shouldExplainInvalidChartRange() {
        // Given: ValidDateRange.message должен объяснять нарушенное правило.
        RequestSpecification request = gateway().queryParam("from", "2026-11-21T00:00:00Z")
                .queryParam("to", "2026-11-20T00:00:00Z");

        // When
        Response response = request.get("/api/dashboard/charts");

        // Then
        response.then().statusCode(400).body("message", containsString("dateFrom must not be after dateTo"));
    }

    @Test
    void shouldIdentifyInvalidGenerationField() {
        // Given: условие практики требует имя нарушенного поля в теле ошибки.
        RequestSpecification request = gateway().body(Map.of("count", 1));

        // When
        Response response = request.post("/api/cards/generate");

        // Then
        response.then().statusCode(400).body("message", containsString("bins"),
                "message", containsString("must not be empty"));
    }

    @ParameterizedTest
    @CsvSource({"status,UNKNOWN", "startDate,yesterday", "endDate,yesterday"})
    void shouldRejectMalformedCardFilterWith400(String field, String value) {
        // Given: невалидные query-параметры CardController должны давать 400.
        String type = Map.of("status", "CardModelStatus", "startDate", "Instant", "endDate", "Instant").get(field);
        RequestSpecification request = given().spec(Api.CARDS).queryParam(field, value);

        // When
        Response response = request.get("/api/cards");

        // Then
        response.then().statusCode(400).body("serviceName", equalTo("card-management"),
                "message", containsString(field), "message", containsString(type));
    }

    @ParameterizedTest
    @CsvSource({"currencyCode,ABC", "terminalType,UNKNOWN", "stan,ABCDEF", "processingCode,ABCDEF"})
    void shouldRejectDocumentedFieldFormatViolation(String field, String value) {
        // Given: числовые коды и перечисление terminalType из docs/api-spec.md и tz/02-gateway.md.
        String rule = Map.of("currencyCode", "digits", "stan", "digits", "processingCode", "digits",
                "terminalType", "POS|ATM|ECOM").get(field);
        String pan = createCard().path("pan");

        // When
        Response response = gateway().body(Data.changed(Data.payment(pan), field, value)).post("/api/transactions");

        // Then
        response.then().statusCode(400).body("message", containsString(field),
                "message", matchesPattern("(?is).*(" + rule + ").*"));
    }

    @Test
    void shouldReturnResponseMti0110() {
        // Given: docs/api-spec.md, AuthorizationResponse.mti = 0110.
        String pan = createCard().path("pan");

        // When
        Response response = gateway().body(Data.payment(pan)).post("/api/transactions");

        // Then
        response.then().statusCode(200).body("mti", equalTo("0110"));
    }

    @Test
    void shouldReturnExpiryInDocumentedMmYyFormat() {
        // Given: docs/api-spec.md, Card.expiryDate = MMYY.
        RequestSpecification request = given().spec(Api.CARDS).body(Data.card());

        // When
        Response response = request.post("/api/cards");

        // Then
        response.then().statusCode(201).body("expiryDate", matchesPattern("(0[1-9]|1[0-2])\\d{2}"));
    }

    @Test
    void shouldReturn400ForMalformedCardJson() {
        // Given: CardController — ошибки входных данных 400.
        RequestSpecification request = given().spec(Api.CARDS).body("{");

        // When
        Response response = request.post("/api/cards");

        // Then
        response.then().statusCode(400).body("serviceName", equalTo("card-management"), "message", notNullValue());
    }

    @Test
    void shouldRejectMissingReserveAmountAsInputError() {
        // Given: обязательная сумма резерва в tz/05-card-management.md.
        String pan = createCard().path("pan");

        // When
        Response response = given().spec(Api.CARDS).body(Map.of("rrn", Data.rrn()))
                .post("/api/cards/{pan}/reserve", pan);

        // Then
        response.then().statusCode(400).body("serviceName", equalTo("card-management"),
                "message", containsString("amount"), "message", containsString("null"));
    }

    @Test
    void shouldNotRefundMoreThanReserved() {
        // Given: возврат по резерву не должен создавать дополнительный рубль/копейку, tz/05, rollback.
        String pan = createCard().path("pan");
        String rrn = Data.rrn();
        gateway().body(Map.of("amount", 100, "rrn", rrn)).post("/api/cards/{pan}/reserve", pan)
                .then().statusCode(200).body("availableBalance", equalTo(900));

        // When
        Response response = gateway().body(Map.of("pan", pan, "amount", 101, "rrn", rrn))
                .post("/api/cards/{pan}/rollback", pan);

        // Then
        response.then().statusCode(400).body("serviceName", equalTo("card-management"),
                "message", containsString("amount"), "message", matchesPattern("(?is).*(reserv|exceed|greater).*"));
        balance(pan, 900);
    }

    @Test
    void shouldNameInvalidAuthorizationField() {
        // Given: требование практики 5 — ошибка должна указывать нарушенное поле и правило.
        Map<String, Object> request = Data.changed(Data.payment(Data.missingPan()), "amount", -1);

        // When
        Response response = given().spec(Api.AUTH).body(request).post("/api/internal/authorize");

        // Then
        response.then().statusCode(400).body("message", containsString("amount"),
                "message", matchesPattern("(?is).*(negative|greater than|positive).*"));
    }

    @Test
    void shouldRejectZeroAtAuthorizationBoundary() {
        // Given: tz/04, положительная сумма; Gateway также требует amount > 0.
        String pan = createCard().path("pan");

        // When
        Response response = given().spec(Api.AUTH).body(Data.changed(Data.payment(pan), "amount", 0))
                .post("/api/internal/authorize");

        // Then
        response.then().statusCode(400).body("message", containsString("amount"), "message", containsString("greater than 0"));
    }

    @Test
    void shouldKeepIdenticalNanosecondMessageIdempotent() {
        // Given: InternalTransactionController — повтор с теми же данными 200; ISO 8601 поддерживает доли секунды.
        Map<String, Object> message = Data.changed(Data.transaction(Data.missingPan()),
                "transmissionDateTime", "2026-11-19T12:00:00.123456789Z");
        given().spec(Api.LOGGER).body(message).post("/api/internal/log").then().statusCode(201)
                .body("id", equalTo(message.get("id")));

        // When
        Response response = given().spec(Api.LOGGER).body(message).post("/api/internal/log");

        // Then
        response.then().statusCode(200).body("id", equalTo(message.get("id")));
    }

    @Test
    void shouldRoutePublicMerchantListThroughGateway() {
        // Given: публичный SimulationController.merchants, остальные simulator endpoints доступны через Gateway.
        RequestSpecification request = gateway();

        // When
        Response response = request.get("/api/simulator/merchants");

        // Then
        response.then().statusCode(200).body("[0].id", org.hamcrest.Matchers.notNullValue());
    }

    @Test
    void shouldReturnDbUnavailableOutcomeInsteadOfUnhandledRollbackError() {
        // Given: AuthServiceImpl должен преобразовать ошибку записи usage в DB_UNAVAILABLE.
        Response card = createCard();
        String pan = card.path("pan");
        Map<String, Object> body = card.jsonPath().getMap("");
        BigDecimal huge = new BigDecimal("1E+50");
        body.putAll(Map.of("dailyLimit", huge, "monthlyLimit", huge, "availableBalance", huge));
        FaultApiTest.stub("GET", "/cms/api/cards/" + pan, 200, body);

        // When
        Response response = given().spec(Api.AUTH).body(Data.changed(Data.payment(pan), "amount", huge))
                .post("/api/internal/authorize");

        // Then
        response.then().statusCode(400).body("responseCode", equalTo("96"), "declineReason", equalTo("DB_UNAVAILABLE"));
    }
}
