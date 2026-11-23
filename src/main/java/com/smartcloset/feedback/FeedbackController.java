package com.smartcloset.feedback;

import com.smartcloset.image.ProcessingException;
import com.smartcloset.security.ClosetIdentity;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

/**
 * End-user feedback routes (design §5). options, challenge and submit are open to signed-out visitors (SecurityConfiguration) but
 * still need the CSRF token; who submits comes from the session, never from the body. Nothing here logs the text, the contact,
 * the address or the user agent.
 */
@RestController
@RequestMapping("/api/feedback")
class FeedbackController {
    static final int MAX_REQUEST_BYTES = 8 * 1024;
    private final FeedbackService feedback;
    private final ObjectMapper json;

    FeedbackController(FeedbackService feedback, ObjectMapper json) { this.feedback = feedback; this.json = json; }

    @GetMapping("/options")
    FeedbackService.Options options() { return feedback.options(ClosetIdentity.accountUsername()); }

    @GetMapping("/challenge")
    FeedbackChallenges.Challenge challenge() { return feedback.challenge(); }

    @PostMapping(consumes = "application/json")
    ResponseEntity<FeedbackService.Receipt> submit(HttpServletRequest request) throws IOException {
        byte[] body = request.getInputStream().readNBytes(MAX_REQUEST_BYTES + 1);
        if (body.length > MAX_REQUEST_BYTES) throw new ProcessingException(HttpStatus.PAYLOAD_TOO_LARGE, "FEEDBACK_TOO_LARGE", "内容太长了。");
        FeedbackService.Submission submission;
        try { submission = json.readValue(body, FeedbackService.Submission.class); }
        catch (JacksonException e) { throw new ProcessingException(HttpStatus.BAD_REQUEST, "FEEDBACK_INVALID", "请写下你想反馈的内容。"); }
        var receipt = feedback.submit(submission, ClosetIdentity.accountUsername(), request.getRemoteAddr());
        return ResponseEntity.status(receipt.duplicate() ? HttpStatus.OK : HttpStatus.CREATED).body(receipt);
    }

    @GetMapping("/mine")
    FeedbackService.MinePage mine(@RequestParam(defaultValue = "1") int page, @RequestParam(defaultValue = "20") int size) {
        String username = ClosetIdentity.accountUsername();
        if (username == null) throw new ProcessingException(HttpStatus.UNAUTHORIZED, "AUTHENTICATION_REQUIRED", "登录已失效，请重新登录。");
        return feedback.mine(username, page, size);
    }

    @Configuration
    @EnableConfigurationProperties(FeedbackProperties.class)
    static class Settings {}
}
