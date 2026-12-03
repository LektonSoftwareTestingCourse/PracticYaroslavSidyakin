package com.processing.apitests;

import com.processing.apitests.support.ApiSupport;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.matchesPattern;
import static org.hamcrest.Matchers.notNullValue;

@DisplayName("gateway/application.yml: OpenAPI routes")
class DocumentationApiTest extends ApiSupport {
    @ParameterizedTest
    @ValueSource(strings = {"/v3/api-docs", "/switch-docs", "/logger-docs",
        "/terminal-docs", "/merchant-docs", "/cards-docs"})
    void shouldExposeOpenApiDocumentWhenGatewayDocumentationRouteIsRequested(String endpoint) {
        given().spec(gateway())
        .when().get(endpoint)
        .then().statusCode(200)
            .body("openapi", matchesPattern("3\\.[01]\\..*"))
            .body("info.title", notNullValue())
            .body("paths", notNullValue());
    }
}
