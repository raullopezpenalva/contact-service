package com.raullopezpenalva.contact_service.modules.contact.application.service;

import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;

import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.UUID;

import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.raullopezpenalva.contact_service.modules.contact.api.dto.admin.request.UpdateContactMessageStatusRequest;
import com.raullopezpenalva.contact_service.modules.contact.api.dto.admin.response.ExtendedContactMessageAdminResponse;
import com.raullopezpenalva.contact_service.modules.contact.api.dto.admin.response.SimpleContactMessageAdminResponse;
import com.raullopezpenalva.contact_service.modules.contact.api.dto.admin.response.UpdateContactMessageStatusResponse;
import com.raullopezpenalva.contact_service.modules.contact.application.exception.MessageConflictException;
import com.raullopezpenalva.contact_service.modules.contact.application.exception.ResourceNotFoundException;
import com.raullopezpenalva.contact_service.modules.contact.application.mapper.ContactMessageAdminMapper;
import com.raullopezpenalva.contact_service.modules.contact.domain.model.ContactMessage;
import com.raullopezpenalva.contact_service.modules.contact.domain.model.ContactMessageStatus;
import com.raullopezpenalva.contact_service.modules.contact.infrastructure.repository.ContactMessageRepository;


@Service
public class ContactAdminService {

    // Repository used to perform CRUD operations on ContactMessage entities
    private final ContactMessageRepository contactMessageRepository;

    // Constructor-based dependency injection for the repository
    public ContactAdminService(ContactMessageRepository contactMessageRepository) {
        this.contactMessageRepository = contactMessageRepository;
    }

    // Retrieves a paginated list of contact messages for admin view, optionally filtered by status.
    public Page<SimpleContactMessageAdminResponse> getContactMessages(ContactMessageStatus status, Pageable pageable) {
        
        Pageable sorted = PageRequest.of(
            pageable.getPageNumber(),
            pageable.getPageSize(),
            Sort.by(Sort.Direction.DESC, "createdAt")
        );

        Page<ContactMessage> page = (status == null)
            ? contactMessageRepository.findAll(sorted)
            : contactMessageRepository.findByStatus(status, sorted);
            
        return page.map(ContactMessageAdminMapper::toSimpleAdminResponse);

    }

    // Retrieves a contact message by its unique identifier and maps it to an extended admin response.
    public ExtendedContactMessageAdminResponse getContactMessageById(UUID id) {
        ContactMessage message = contactMessageRepository
            .findById(id)
            .orElseThrow(() -> new ResourceNotFoundException(
                "Contact message not found with id: " + id
            ));
        return ContactMessageAdminMapper.toExtendedAdminResponse(message);
    }

    @Transactional
    public UpdateContactMessageStatusResponse updateContactMessageStatus(UUID id, UpdateContactMessageStatusRequest request) {
        ContactMessage message = contactMessageRepository
            .findById(id)
            .orElseThrow(() -> new ResourceNotFoundException(
                "Contact message not found with id: " + id
            ));
        if (message.getRevision() != request.revision() || message.getStatus() == ContactMessageStatus.NOTIFICATION_FAILED) {
            throw new MessageConflictException();
        }

        message.setStatus(request.status());
        if (request.hasAdminNote()) message.setAdminNote(request.adminNote());

        // Even a repeated action consumes exactly one revision. Keep a dirty field
        // at database precision when two writes share the same clock tick.
        LocalDateTime now = LocalDateTime.now().truncatedTo(ChronoUnit.MICROS);
        message.setUpdatedAt(now.equals(message.getUpdatedAt()) ? now.plus(1, ChronoUnit.MICROS) : now);
        try {
            // Flush the managed entity here so @Version checks the original row
            // and the response contains the incremented revision.
            contactMessageRepository.flush();
        } catch (OptimisticLockingFailureException conflict) {
            throw new MessageConflictException();
        }
        return ContactMessageAdminMapper.toUpdateStatusResponse(message);
    }
}
