package com.smartcloset.announcement;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;

/** Design A13: with closet.announcement.enabled=false every /api/announcements route answers 404, signed in or not. */
@SpringBootTest(properties = {"spring.config.import=optional:file:./target/no-local-secrets.yml", "closet.model-path=target/absent.onnx",
        "closet.management.enabled=false", "closet.announcement.enabled=false"})
class AnnouncementDisabledTest extends AnnouncementTestBase {

    @Test void everyRouteIsNotFound() throws Exception {
        var s = session(account());
        mvc.perform(get("/api/announcements/active").session(s)).andExpect(status().isNotFound());
        mvc.perform(get("/api/announcements").session(s)).andExpect(status().isNotFound());
        mvc.perform(get("/api/announcements/00000000-0000-0000-0000-000000000000").session(s)).andExpect(status().isNotFound());
        mvc.perform(get("/api/announcements/public").param("slot", "LOGIN")).andExpect(status().isNotFound());
        report(s, null, "MOBILE").andExpect(status().isNotFound());
        report(null, "203.0.113.9", "MOBILE").andExpect(status().isNotFound());
    }
}
