package com.yorijori.common.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import io.swagger.v3.oas.annotations.Operation;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springdoc.core.customizers.OpenApiCustomizer;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.SpringBootConfiguration;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.test.context.FilteredClassLoader;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.runner.ReactiveWebApplicationContextRunner;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.json.JsonMapper;

class ApiDocsAutoConfigurationTest {

    @Nested
    @SpringBootTest(classes = TestApplication.class,
            properties = {"SWAGGER_ENABLED=true", "spring.application.name=sample-service"})
    @AutoConfigureMockMvc
    class Enabled {

        @Autowired
        private MockMvc mockMvc;

        @Test
        void describesServiceInApiIdOrder() throws Exception {
            String docs = mockMvc.perform(get("/v3/api-docs"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.info.title").value("sample-service"))
                    .andExpect(jsonPath("$.info.description", containsString("success, data, error")))
                    .andReturn().getResponse().getContentAsString();

            assertThat(JsonMapper.shared().readTree(docs).get("paths").propertyNames())
                    .containsExactly("/z-first", "/m-second", "/b-tenth", "/internal/a", "/no-id");
        }
    }

    @Nested
    @SpringBootTest(classes = TestApplication.class)
    @AutoConfigureMockMvc
    class DisabledByDefault {

        @Autowired
        private MockMvc mockMvc;

        @Test
        void servesNoDocs() throws Exception {
            mockMvc.perform(get("/v3/api-docs")).andExpect(status().isNotFound());
            mockMvc.perform(get("/z-first")).andExpect(status().isOk());
        }
    }

    @Test
    void doesNothingWithoutSpringdoc() {
        new WebApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(ApiDocsAutoConfiguration.class))
                .withClassLoader(new FilteredClassLoader("org.springdoc", "io.swagger"))
                .run(context -> assertThat(context).hasNotFailed()
                        .doesNotHaveBean(ApiDocsAutoConfiguration.class));
    }

    @Test
    void doesNothingInWebFlux() {
        new ReactiveWebApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(ApiDocsAutoConfiguration.class))
                .run(context -> assertThat(context).hasNotFailed().doesNotHaveBean(OpenApiCustomizer.class));
    }

    @SpringBootConfiguration
    @EnableAutoConfiguration
    @Import(SampleController.class)
    static class TestApplication {
    }

    @RestController
    static class SampleController {

        @GetMapping("/no-id")
        void noId() {
        }

        @Operation(summary = "API-SMP-I01 내부")
        @GetMapping("/internal/a")
        void internal() {
        }

        @Operation(summary = "API-SMP-010 열 번째")
        @GetMapping("/b-tenth")
        void tenth() {
        }

        @Operation(summary = "API-SMP-002 두 번째")
        @GetMapping("/m-second")
        void second() {
        }

        @Operation(summary = "API-SMP-011 같은 주소의 다른 메서드")
        @DeleteMapping("/z-first")
        void eleventh() {
        }

        @Operation(summary = "API-SMP-001 첫 번째")
        @GetMapping("/z-first")
        void first() {
        }
    }
}
