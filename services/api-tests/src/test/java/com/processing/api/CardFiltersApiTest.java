package com.processing.api;

import com.processing.api.support.Api;
import com.processing.api.support.ApiTest;
import com.processing.api.support.Data;
import io.restassured.response.Response;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static com.processing.api.support.Api.gateway;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsInAnyOrder;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasSize;

// Источники: CardController.getCards и CardCriteriaBuilderJpaRepositoryImpl.
class CardFiltersApiTest extends ApiTest {
    @Test
    void shouldBulkUpdateOnlyOwnBin() {
        // Given
        String bin = ownBin();
        String pan = createCard(Data.changed(Data.card(), "bin", bin)).path("pan");

        // When
        Response response = gateway().body(Map.of("bins", List.of(bin), "status", "BLOCKED"))
                .post("/api/cards/bulk-update");

        // Then
        response.then().statusCode(200).body("updated", equalTo(1));
        given().spec(Api.CARDS).get("/api/cards/{pan}", pan).then().statusCode(200)
                .body("status", equalTo("BLOCKED"));
    }

    @Test
    void shouldAcceptMaximumPageLimit() {
        // Given
        String bin = ownBin();
        String pan = createCard(Data.changed(Data.card(), "bin", bin)).path("pan");

        // When
        Response response = gateway().queryParam("bin", bin).queryParam("limit", 10000).get("/api/cards");

        // Then
        response.then().statusCode(200).body("total", equalTo(1), "cards", hasSize(1), "cards[0].pan", equalTo(pan));
    }

    @Test
    void shouldPaginateOnlyOwnBinWithoutRepeatingCards() {
        // Given
        String bin = ownBin();
        String first = createCard(Data.changed(Data.card(), "bin", bin)).path("pan");
        String second = createCard(Data.changed(Data.card(), "bin", bin)).path("pan");
        String firstPage = gateway().queryParam("bin", bin).queryParam("limit", 1).queryParam("offset", 0)
                .get("/api/cards").then().statusCode(200).body("total", equalTo(2), "cards", hasSize(1))
                .extract().path("cards[0].pan");

        // When
        Response response = gateway().queryParam("bin", bin).queryParam("limit", 1).queryParam("offset", 1)
                .get("/api/cards");

        // Then
        response.then().statusCode(200).body("total", equalTo(2), "cards", hasSize(1));
        String secondPage = response.path("cards[0].pan");
        org.junit.jupiter.api.Assertions.assertNotEquals(firstPage, secondPage);
        org.hamcrest.MatcherAssert.assertThat(List.of(firstPage, secondPage), containsInAnyOrder(first, second));
    }

    @ParameterizedTest
    @CsvSource({"0,0,0,0,0,0", "0,1,1,1,1,0", "1,0,1,1,0,1", "1,1,0,0,1,1",
            "1,1,1,0,0,0", "1,0,0,1,1,0", "0,1,0,1,0,1", "0,0,1,0,1,1"})
    void shouldCombineCardFiltersPairwise(int status, int issuer, int start, int end, int page, int offset) {
        // Given: L8 покрывает все пары шести двоичных факторов, BIN фиксирует собственную выборку.
        String bin = ownBin();
        String pan = createCard(Data.changed(Data.card(), "bin", bin)).path("pan");
        String blocked = createCard(Data.changed(Data.card(), "bin", bin)).path("pan");
        gateway().body(Map.of("status", "BLOCKED")).patch("/api/cards/{pan}", blocked).then().statusCode(200)
                .body("status", equalTo("BLOCKED"));
        Map<String, Object> filters = new LinkedHashMap<>();
        filters.put("bin", bin);
        filters.put("status", new String[]{"ACTIVE", "BLOCKED"}[status]);
        filters.put("limit", page + 1);
        filters.put("offset", offset);
        addOptional(filters, "issuerId", "ISS001", issuer);
        addOptional(filters, "startDate", "2000-01-01T00:00:00Z", start);
        addOptional(filters, "endDate", "2100-01-01T00:00:00Z", end);

        // When
        Response response = gateway().queryParams(filters).get("/api/cards");

        // Then
        response.then().statusCode(200).body("total", equalTo(1), "cards", hasSize(1 - offset));
        List<String> expected = List.of(new String[]{pan, blocked}[status]).stream().skip(offset).toList();
        response.then().body("cards.pan", equalTo(expected));
    }

    @ParameterizedTest
    @ValueSource(strings = {"startDate", "endDate", "issuerId"})
    void shouldReturnEmptySelectionForNonMatchingFilter(String field) {
        // Given
        String bin = ownBin();
        Response card = createCard(Data.changed(Data.card(), "bin", bin));
        Instant created = Instant.parse(card.path("createdAt"));
        Map<String, String> values = Map.of("startDate", created.plusSeconds(1).toString(),
                "endDate", created.minusSeconds(1).toString(), "issuerId", "OTHER");

        // When
        Response response = gateway().queryParam("bin", bin).queryParam(field, values.get(field)).get("/api/cards");

        // Then
        response.then().statusCode(200).body("total", equalTo(0), "cards", hasSize(0));
    }

    @ParameterizedTest
    @CsvSource({"limit,0,must be greater than 0", "limit,-1,must be greater than 0", "offset,-1,negative",
            "bin,40000,exactly 6 digits", "bin,4000000,exactly 6 digits", "bin,40000X,exactly 6 digits",
            "issuerId,lower,must match", "issuerId,ABCDEFGHIJK,size must be between 1 and 10",
            "issuerId,'',size must be between 1 and 10"})
    void shouldRejectInvalidCardFilter(String field, String value, String rule) {
        // Given
        RequestSpecification request = gateway().queryParam(field, value);

        // When
        Response response = request.get("/api/cards");

        // Then
        response.then().statusCode(400).body("serviceName", equalTo("card-management"),
                "message", containsString(field), "message", containsString(rule));
    }

    @Test
    void shouldRejectPageAboveMaximum() {
        // Given
        RequestSpecification request = gateway().queryParam("limit", 10001);

        // When
        Response response = request.get("/api/cards");

        // Then
        response.then().statusCode(413).body("serviceName", equalTo("card-management"),
                "error", equalTo("TooLargeLimitException"));
    }

    @Test
    void shouldReturnTotalButEmptyPagePastEnd() {
        // Given
        String bin = ownBin();
        createCard(Data.changed(Data.card(), "bin", bin));

        // When
        Response response = gateway().queryParam("bin", bin).queryParam("offset", 1).get("/api/cards");

        // Then
        response.then().statusCode(200).body("total", equalTo(1), "cards", hasSize(0));
    }

    @ParameterizedTest
    @ValueSource(strings = {"A", "ABCDEFGHIJ"})
    void shouldAcceptIssuerIdLengthBoundaries(String issuerId) {
        // Given
        String bin = ownBin(issuerId);
        String pan = createCard(Data.changed(Data.card(), "bin", bin)).path("pan");

        // When
        Response response = gateway().queryParam("bin", bin).queryParam("issuerId", issuerId).get("/api/cards");

        // Then
        response.then().statusCode(200).body("total", equalTo(1), "cards", hasSize(1),
                "cards[0].pan", equalTo(pan), "cards[0].issuerId", equalTo(issuerId));
    }

    @ParameterizedTest
    @CsvSource({"0,0,1", "1,-1,0"})
    void shouldCheckCreationDateEqualityAndReversedRange(int startShift, int endShift, int expected) {
        // Given: startDate/endDate включают границу; берём дату после сохранения в PostgreSQL.
        String bin = ownBin();
        String pan = createCard(Data.changed(Data.card(), "bin", bin)).path("pan");
        String stored = given().spec(Api.CARDS).get("/api/cards/{pan}", pan)
                .then().statusCode(200).extract().path("createdAt");
        Instant createdAt = Instant.parse(stored);

        // When
        Response response = gateway().queryParam("bin", bin)
                .queryParam("startDate", createdAt.plusSeconds(startShift).toString())
                .queryParam("endDate", createdAt.plusSeconds(endShift).toString()).get("/api/cards");

        // Then
        response.then().statusCode(200).body("total", equalTo(expected), "cards", hasSize(expected));
    }

    @Test
    void shouldAcceptOffsetAtIntegerMaximum() {
        // Given: CardController принимает неотрицательный Long, не только малые номера страниц.
        String bin = ownBin();
        createCard(Data.changed(Data.card(), "bin", bin));

        // When
        Response response = gateway().queryParam("bin", bin).queryParam("offset", Integer.MAX_VALUE).get("/api/cards");

        // Then
        response.then().statusCode(200).body("total", equalTo(1), "cards", hasSize(0));
    }

    private void addOptional(Map<String, Object> filters, String field, Object value, int enabled) {
        if (enabled == 1) {
            filters.put(field, value);
        }
    }
}
