package com.processing.apitests.support;

import io.restassured.builder.RequestSpecBuilder;
import io.restassured.filter.log.LogDetail;
import io.restassured.http.ContentType;
import io.restassured.response.Response;
import io.restassured.specification.RequestSpecification;

import java.util.Map;

import static io.restassured.RestAssured.given;

public abstract class ApiSupport {
    protected static RequestSpecification gateway() {
        return specification("gateway", 18080);
    }

    protected static RequestSpecification limitedGateway() {
        return specification("gateway-limits", 18090);
    }

    public static RequestSpecification cards() {
        return specification("cards", 18081);
    }

    protected static RequestSpecification switchService() {
        return specification("switch", 18082);
    }

    protected static RequestSpecification authorization() {
        return specification("authorization", 18083);
    }

    protected static RequestSpecification merchant() {
        return specification("merchant", 18084);
    }

    protected static RequestSpecification terminal() {
        return specification("terminal", 18085);
    }

    protected static RequestSpecification logger() {
        return specification("logger", 18088);
    }

    protected static RequestSpecification binLookup() {
        return specification("bin", 18096);
    }

    protected static RequestSpecification faults() {
        return specification("faults", 19000);
    }

    public static Response store(Map<String, Object> transaction) {
        return given().spec(logger()).body(transaction)
            .when().post("/api/internal/log")
            .then().statusCode(201).extract().response();
    }

    private static RequestSpecification specification(String service, int port) {
        return new RequestSpecBuilder()
            .setBaseUri(System.getProperty("api." + service + ".url", "http://localhost:" + port))
            .setContentType(ContentType.JSON)
            .setAccept(ContentType.JSON)
            .setConfig(io.restassured.config.RestAssuredConfig.config().logConfig(
                io.restassured.config.LogConfig.logConfig().enableLoggingOfRequestAndResponseIfValidationFails(LogDetail.ALL)))
            .build();
    }
}
