package com.raullopezpenalva.contact_service;

import java.util.UUID;
import com.raullopezpenalva.contact_service.modules.contact.domain.model.*;
import com.raullopezpenalva.contact_service.modules.contact.domain.events.ContactRequestCreatedEvent;
import com.raullopezpenalva.contact_service.modules.contact.infrastructure.repository.ContactMessageRepository;
import com.raullopezpenalva.contact_service.modules.platform.notification.infrastructure.emailSender.EmailClient;
import com.raullopezpenalva.contact_service.modules.platform.notification.infrastructure.telegram.TelegramClient;
import com.raullopezpenalva.contact_service.shared.events.EventPublisher;
import org.junit.jupiter.api.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.httpBasic;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

@SpringBootTest(properties={"app.security.rate-limit.contactrequest.max-requests=100",
    "app.security.rate-limit.admin.max-requests=150"})
@AutoConfigureMockMvc(print=org.springframework.boot.test.autoconfigure.web.servlet.MockMvcPrint.NONE)
@ActiveProfiles("test")
class ContactApiIT extends JwtTestSupport {
    static final String ADMIN="/api/v1/admin/contact/messages";
    @Autowired MockMvc mvc;
    @Autowired ContactMessageRepository repository;
    @MockitoBean EmailClient email;
    @MockitoBean TelegramClient telegram;
    @MockitoBean EventPublisher events;
    @BeforeEach void clean() { repository.deleteAll(); }
    ContactMessage message(String subject, ContactMessageStatus status) {
        var m=new ContactMessage();m.setEmail("person@example.com");m.setSubject(subject);
        m.setContent("A meaningful message body.");m.setStatus(status);
        return repository.saveAndFlush(m);
    }
    @Test void createsMessageAndPublishesMatchingEvent() throws Exception {
        mvc.perform(post("/api/v1/contact/messages").contentType("application/json")
            .content("{\"email\":\"person@example.com\",\"subject\":\"Hello\",\"content\":\"A meaningful message body.\"}"))
            .andExpect(status().isCreated()).andExpect(jsonPath("$.createdAt").exists());
        var saved=repository.findAll().getFirst();assertEquals(ContactMessageStatus.NEW,saved.getStatus());
        verify(events).publish(argThat(e -> e instanceof ContactRequestCreatedEvent c
            && c.contactRequestId().equals(saved.getId()) && c.email().equals(saved.getEmail())));
    }
    @ParameterizedTest
    @ValueSource(strings={"{}", "{", "{\"email\":\"invalid\",\"subject\":\"Hi\",\"content\":\"short\"}"})
    void invalidPublicRequestsReturnStructuredErrorsWithoutSideEffects(String body) throws Exception {
        mvc.perform(post("/api/v1/contact/messages").contentType("application/json").content(body))
            .andExpect(status().isBadRequest()).andExpect(jsonPath("$.status").value(400))
            .andExpect(jsonPath("$.path").value("/api/v1/contact/messages"))
            .andExpect(jsonPath("$.details").isArray());
        assertEquals(0,repository.count());verifyNoInteractions(events,email,telegram);
    }
    @Test void filtersAndPaginatesWithoutExposingMessageContent() throws Exception {
        message("Read message",ContactMessageStatus.READ);message("New message",ContactMessageStatus.NEW);
        mvc.perform(get(ADMIN).param("status","READ").param("size","1").with(adminBearer()))
            .andExpect(status().isOk()).andExpect(jsonPath("$.totalElements").value(1))
            .andExpect(jsonPath("$.content[0].subject").value("Read message"))
            .andExpect(jsonPath("$.content[0].content").doesNotExist());
        mvc.perform(get(ADMIN).param("page","1").param("size","1").with(adminBearer()))
            .andExpect(status().isOk()).andExpect(jsonPath("$.number").value(1))
            .andExpect(jsonPath("$.totalElements").value(2));
    }
    @ParameterizedTest @ValueSource(strings={"management", "status"})
    void managesNotesAndRejectsStaleEditsWithoutEvents(String route) throws Exception {
        var m=message("Detail message",ContactMessageStatus.NEW);var before=m.getUpdatedAt();
        String path = ADMIN + "/" + m.getId();
        String endpoint = path + "/" + route;
        mvc.perform(get(path).with(adminBearer())).andExpect(status().isOk())
            .andExpect(jsonPath("$.content").value(m.getContent()))
            .andExpect(jsonPath("$.revision").value(0));
        String note = "x".repeat(4000);
        mvc.perform(patch(endpoint).with(adminBearer()).contentType("application/json")
            .content("{\"revision\":0,\"status\":\"READ\",\"adminNote\":\""+note+"\"}"))
            .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("READ"))
            .andExpect(jsonPath("$.id").value(m.getId().toString())).andExpect(jsonPath("$.revision").value(1))
            .andExpect(jsonPath("$.adminNote").doesNotHaveJsonPath()).andExpect(jsonPath("$.content").doesNotHaveJsonPath());
        var updated=repository.findById(m.getId()).orElseThrow();
        assertEquals(ContactMessageStatus.READ,updated.getStatus());assertEquals(note,updated.getAdminNote());
        assertTrue(updated.getUpdatedAt().isAfter(before));
        mvc.perform(patch(endpoint).with(adminBearer()).contentType("application/json")
            .content("{\"revision\":1,\"status\":\"ARCHIVED\"}"))
            .andExpect(status().isOk()).andExpect(jsonPath("$.revision").value(2));
        mvc.perform(patch(endpoint).with(adminBearer()).contentType("application/json")
            .content("{\"revision\":1,\"status\":\"SPAM\",\"adminNote\":null}"))
            .andExpect(status().isConflict()).andExpect(jsonPath("$.status").value(409))
            .andExpect(jsonPath("$.path").value(ADMIN + "/{id}/" + route))
            .andExpect(header().string("Cache-Control", "no-store"));
        mvc.perform(get(path).with(adminBearer())).andExpect(status().isOk())
            .andExpect(jsonPath("$.status").value("ARCHIVED")).andExpect(jsonPath("$.revision").value(2))
            .andExpect(jsonPath("$.adminNote").value(note));
        mvc.perform(patch(endpoint).with(adminBearer()).contentType("application/json")
            .content("{\"revision\":2,\"status\":\"NEW\",\"adminNote\":null}"))
            .andExpect(status().isOk()).andExpect(jsonPath("$.revision").value(3));
        mvc.perform(patch(endpoint).with(adminBearer()).contentType("application/json")
            .content("{\"revision\":3,\"status\":\"NEW\"}"))
            .andExpect(status().isOk()).andExpect(jsonPath("$.revision").value(4));
        var saved=repository.findById(m.getId()).orElseThrow();
        assertEquals(4, saved.getRevision());
        assertNull(saved.getAdminNote());
        verifyNoInteractions(events,email,telegram);
    }
    @ParameterizedTest @ValueSource(strings={"management", "status"})
    void missingMessagesReturn404ForReadAndUpdate(String route) throws Exception {
        String path=ADMIN+"/"+UUID.randomUUID();
        mvc.perform(get(path).with(adminBearer())).andExpect(status().isNotFound());
        mvc.perform(patch(path+"/"+route).with(adminBearer()).contentType("application/json")
            .content("{\"revision\":0,\"status\":\"READ\"}")).andExpect(status().isNotFound());
    }
    @ParameterizedTest @ValueSource(strings={"management", "status"})
    void invalidStatusUpdatesDoNotMutateData(String route) throws Exception {
        var m=message("Unchanged message",ContactMessageStatus.NEW);
        String request = "{\"revision\":0,\"status\":\"READ\"";
        for (String body : java.util.List.of("{}", "null", "{\"revision\":0}", "{\"status\":\"READ\"}",
                "{\"revision\":0,\"status\":\"INVALID\"}", "{\"revision\":0,\"status\":\"NOTIFICATION_FAILED\"}",
                "{\"revision\":0,\"status\":null}", "{\"revision\":0,\"status\":1}",
                "{\"revision\":null,\"status\":\"READ\"}", "{\"revision\":-1,\"status\":\"READ\"}",
                "{\"revision\":0.5,\"status\":\"READ\"}", "{\"revision\":\"0\",\"status\":\"READ\"}",
                "{\"revision\":9223372036854775808,\"status\":\"READ\"}",
                request+",\"adminNote\":true}", request+",\"adminNote\":123}", request+",\"adminNote\":{}}",
                request+",\"adminNote\":\"\\u0000\"}", request+",\"adminNote\":\""+"x".repeat(4001)+"\"}",
                request+",\"revision\":0}", request+",\"hasAdminNote\":true}", request+"} {}")) {
            mvc.perform(patch(ADMIN+"/"+m.getId()+"/"+route).with(adminBearer())
                .contentType("application/json").content(body)).andExpect(status().isBadRequest());
        }
        var current = repository.findById(m.getId()).orElseThrow();
        assertEquals(ContactMessageStatus.NEW,current.getStatus());
        assertEquals(0,current.getRevision());
        assertNull(current.getAdminNote());
        verifyNoInteractions(events,email,telegram);
    }
    @ParameterizedTest @ValueSource(strings={"management", "status"})
    void technicalStatusIsReadOnly(String route) throws Exception {
        var m=message("Technical message",ContactMessageStatus.NOTIFICATION_FAILED);
        mvc.perform(patch(ADMIN+"/"+m.getId()+"/"+route).with(adminBearer()).contentType("application/json")
            .content("{\"revision\":0,\"status\":\"READ\",\"adminNote\":\"Synthetic\"}"))
            .andExpect(status().isConflict());
        var current=repository.findById(m.getId()).orElseThrow();
        assertEquals(ContactMessageStatus.NOTIFICATION_FAILED,current.getStatus());
        assertEquals(0,current.getRevision());
        assertNull(current.getAdminNote());
        verifyNoInteractions(events,email,telegram);
    }
    @ParameterizedTest @ValueSource(strings={"?status=INVALID","/invalid-uuid"})
    void invalidAdminParametersReturn400(String suffix) throws Exception {
        mvc.perform(get(ADMIN+suffix).with(adminBearer())).andExpect(status().isBadRequest());
    }
    @Test void nonNumericPageUsesSpringDefault() throws Exception {
        mvc.perform(get(ADMIN).param("page","invalid").with(adminBearer()))
            .andExpect(status().isOk()).andExpect(jsonPath("$.number").value(0));
    }
    @ParameterizedTest @ValueSource(strings={"management", "status"})
    void unauthenticatedUpdatesAreRejected(String route) throws Exception {
        var m=message("Protected message",ContactMessageStatus.NEW);
        mvc.perform(patch(ADMIN+"/"+m.getId()+"/"+route).contentType("application/json")
            .content("{\"revision\":0,\"status\":\"READ\"}")).andExpect(status().isUnauthorized());
        assertEquals(ContactMessageStatus.NEW,repository.findById(m.getId()).orElseThrow().getStatus());
    }
}
