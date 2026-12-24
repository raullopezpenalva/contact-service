package com.raullopezpenalva.contact_service.modules.contact.api.dto.admin.request;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.databind.DeserializationContext;
import com.fasterxml.jackson.databind.JsonDeserializer;
import com.fasterxml.jackson.databind.JsonMappingException;
import com.fasterxml.jackson.databind.annotation.JsonDeserialize;
import com.raullopezpenalva.contact_service.modules.contact.domain.model.ContactMessageStatus;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.PositiveOrZero;
import jakarta.validation.constraints.Size;

@JsonDeserialize(using = UpdateContactMessageStatusRequest.Decoder.class)
public record UpdateContactMessageStatusRequest(
    @NotNull @PositiveOrZero Long revision,
    @NotNull @Schema(allowableValues = {"NEW", "READ", "ARCHIVED", "SPAM"}) ContactMessageStatus status,
    @Size(max = 4000) @Schema(nullable = true, description = "Omit to preserve, null to clear") String adminNote,
    @Schema(hidden = true) boolean hasAdminNote
) {
    // Limit strict input handling to this PATCH. Jackson's default scalar coercions
    // would otherwise turn fractional revisions into integers and ordinals into states.
    static final class Decoder extends JsonDeserializer<UpdateContactMessageStatusRequest> {
        @Override
        public UpdateContactMessageStatusRequest deserialize(JsonParser input, DeserializationContext context)
                throws IOException {
            if (!input.isExpectedStartObjectToken()) throw invalid(input);
            var fields = new HashSet<String>();
            Long revision = null;
            ContactMessageStatus status = null;
            String note = null;
            while (input.nextToken() == JsonToken.FIELD_NAME) {
                String field = input.currentName();
                if (!fields.add(field)) throw invalid(input);
                JsonToken token = input.nextToken();
                switch (field) {
                    case "revision" -> {
                        if (token != JsonToken.VALUE_NUMBER_INT) throw invalid(input);
                        revision = input.getLongValue();
                    }
                    case "status" -> {
                        if (token != JsonToken.VALUE_STRING) throw invalid(input);
                        status = switch (input.getText()) {
                            case "NEW", "READ", "ARCHIVED", "SPAM" -> ContactMessageStatus.valueOf(input.getText());
                            default -> throw invalid(input);
                        };
                    }
                    case "adminNote" -> {
                        if (token != JsonToken.VALUE_NULL && token != JsonToken.VALUE_STRING) throw invalid(input);
                        note = input.getValueAsString();
                        if (note != null && (note.indexOf(0) >= 0 || !StandardCharsets.UTF_8.newEncoder().canEncode(note)))
                            throw invalid(input);
                    }
                    default -> throw invalid(input);
                }
            }
            if (!input.hasToken(JsonToken.END_OBJECT) || input.nextToken() != null) throw invalid(input);
            return new UpdateContactMessageStatusRequest(revision, status, note, fields.contains("adminNote"));
        }

        private JsonMappingException invalid(JsonParser input) {
            return JsonMappingException.from(input, "Invalid message management request");
        }
    }
}
