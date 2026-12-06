package ru.itmo.advisor.app.api;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import ru.itmo.advisor.app.config.SecurityFilter;
import ru.itmo.advisor.app.noise.NoisyTriggerService;

class NoisyTriggerControllerTest {
    @Test
    void onlyConfirmedAuthorizedPostCanApplyAValidPreview() throws Exception {
        var service = mock(NoisyTriggerService.class);
        var security = new SecurityFilter(null, "module-secret", "/unused", "", "/unused");
        var mvc = MockMvcBuilders.standaloneSetup(new NoisyTriggerController(service, security)).build();
        String path = "/api/noisy-triggers/42/apply";
        String body = """
                {"shortMinutes":5,"suggestion":{"kind":"THRESHOLD","before":"last(/h/k)>10","after":"last(/h/k)>11"}}
                """.strip();
        mvc.perform(get("/api/noisy-triggers?shortMinutes=0")).andExpect(status().isBadRequest());
        mvc.perform(get(path)).andExpect(status().isMethodNotAllowed());
        mvc.perform(post(path).contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isForbidden());
        for (String unconfirmed : new String[]{body, body.replaceFirst("\\{", "{\"confirmed\":false,")}) {
            mvc.perform(post(path).header("X-Advisor-Trigger-Token", "module-secret")
                    .contentType(MediaType.APPLICATION_JSON).content(unconfirmed)).andExpect(status().isBadRequest());
        }
        verifyNoInteractions(service);
        String confirmed = body.replaceFirst("\\{", "{\"confirmed\":true,");
        var post = post(path).header("X-Advisor-Trigger-Token", "module-secret")
                .contentType(MediaType.APPLICATION_JSON).content(confirmed);
        when(service.apply(eq("42"), eq(5), any())).thenReturn(true, false);
        mvc.perform(post).andExpect(status().isNoContent());
        mvc.perform(post).andExpect(status().isConflict());
    }
}
