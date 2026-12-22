package com.alksv1.campaignlink.config;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.test.web.servlet.MockMvc;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:openapi_scalar_disabled_test;MODE=MySQL",
        "spring.datasource.driver-class-name=org.h2.Driver",
        "spring.datasource.username=sa",
        "spring.datasource.password=",
        "springdoc.api-docs.enabled=false",
        "scalar.enabled=false"
})
@AutoConfigureMockMvc
class OpenApiScalarDisabledTest {

    @Autowired
    private MockMvc mvc;

    @Test
    void disablesOpenApiAndScalarEndpointsWhenTurnedOff() throws Exception {
        mvc.perform(get("/v3/api-docs")).andExpect(status().isNotFound());
        mvc.perform(get("/scalar")).andExpect(status().isNotFound());
    }
}
