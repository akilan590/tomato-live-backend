package com.tomato.live;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.autoconfigure.web.servlet.MockMvcPrint;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.annotation.Transactional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest(properties = "app.eval.enabled=true")
@ActiveProfiles("dev")
@AutoConfigureMockMvc(print = MockMvcPrint.NONE)
@EnabledIfEnvironmentVariable(named = "RUN_DB_TESTS", matches = "true")
class EvaluationTest {
    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;

    @Test
    @Transactional
    void actorsHaveWorkingTokensLocationsAndCapacity() throws Exception {
        String request = """
                {"riders":5,"restaurants":2,"customers":3,"near":{"lat":13.0827,"lng":80.2707},"rider_capacity":2}
                """;
        mvc.perform(post("/api/eval/actors").contentType(MediaType.APPLICATION_JSON)
                .content(request.replace("13.0827", "91"))).andExpect(status().isBadRequest());
        mvc.perform(post("/api/eval/actors").contentType(MediaType.APPLICATION_JSON)
                .content(request.replace("5,", "-1,"))).andExpect(status().isBadRequest());
        var result = mvc.perform(post("/api/eval/actors").contentType(MediaType.APPLICATION_JSON).content(request))
                .andExpect(status().isOk()).andReturn();
        var actors = json.readTree(result.getResponse().getContentAsString());
        assertThat(actors.get("restaurants").size()).isEqualTo(2);
        assertThat(actors.get("customers").size()).isEqualTo(3);
        assertThat(actors.get("riders").size()).isEqualTo(5);
        var rider = actors.get("riders").get(0);
        String token = "Bearer " + rider.get("token").asText();
        mvc.perform(get("/api/riders/me").header("Authorization", token))
                .andExpect(jsonPath("$.capacity").value(2)).andExpect(jsonPath("$.available").value(true));
        mvc.perform(get("/api/riders/{id}/location", rider.get("id").asText()).header("Authorization", token))
                .andExpect(jsonPath("$.latitude").value(13.0827)).andExpect(jsonPath("$.online").value(true));
        mvc.perform(get("/api/riders/{id}/offers", actors.get("riders").get(1).get("id").asText())
                .header("Authorization", token)).andExpect(status().isForbidden());
    }

    @Test
    void publicDocsDescribeTheChallenge() throws Exception {
        mvc.perform(get("/docs")).andExpect(status().is3xxRedirection());
        var result = mvc.perform(get("/api/docs")).andExpect(status().isOk()).andReturn();
        var api = json.readTree(result.getResponse().getContentAsString());
        assertThat(api.at("/components/securitySchemes/bearerAuth/scheme").asText()).isEqualTo("bearer");
        var paths = api.get("paths");
        for (String path : new String[]{"/orders", "/orders/{id}", "/orders/{id}/status", "/orders/{id}/track",
                "/payments/webhook", "/support/ask", "/eval/actors", "/riders/me/location", "/riders/{id}/location",
                "/riders/me/offers", "/riders/{id}/offers", "/riders/{id}/offers/{offerId}/accept",
                "/riders/me/offers/{offerId}/accept"}) {
            assertThat(paths.has("/api" + path)).as(path).isTrue();
        }
    }
}
