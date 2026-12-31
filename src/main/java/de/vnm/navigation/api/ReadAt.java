package de.vnm.navigation.api;

import com.fasterxml.jackson.databind.JsonNode;
import de.vnm.navigation.service.CachedResourceService;
import org.springframework.http.ResponseEntity;

/**
 * The {@value #HEADER} header (meta#518): a stored answer looks like a live one, so its age travels
 * beside the body. Not {@code Last-Modified}: browsers would start to cache by it.
 */
final class ReadAt {

    static final String HEADER = "X-Read-At";
    static final String DESCRIPTION = "When the body was read from the game (ISO 8601 instant): the stored row's time, "
            + "or now for a live read. Absent if the stored time is unreadable.";

    private ReadAt() {}

    static ResponseEntity<JsonNode> ok(CachedResourceService.Answer answer) {
        ResponseEntity.BodyBuilder response = ResponseEntity.ok();
        if (answer.readAt() != null) {
            response.header(HEADER, answer.readAt().toString());
        }
        return response.body(answer.data());
    }
}
