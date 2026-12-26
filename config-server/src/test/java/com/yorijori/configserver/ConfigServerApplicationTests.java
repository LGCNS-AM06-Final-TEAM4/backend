package com.yorijori.configserver;

import static org.hamcrest.Matchers.hasItem;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;

@SpringBootTest
@ActiveProfiles("native")
class ConfigServerApplicationTests {

    @Test
    void servesClasspathCombinationSettings(@Autowired WebApplicationContext context) throws Exception {
        MockMvcBuilders.webAppContextSetup(context).build()
                .perform(get("/combination-service/dev"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.propertySources[*].source['openai.model']", hasItem("gpt-5.4-mini")))
                .andExpect(jsonPath("$.propertySources[*].source['openai.timeout-seconds']", hasItem(60)))
                .andExpect(jsonPath("$.propertySources[*].source['openai.max-output-tokens']", hasItem(4000)));
    }
}
