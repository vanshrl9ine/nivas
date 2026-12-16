package com.nivas.lead;

import java.util.List;
import java.util.UUID;

import org.springframework.data.jpa.repository.JpaRepository;

import com.nivas.lead.domain.LeadNote;

public interface LeadNoteRepository extends JpaRepository<LeadNote, UUID> {

    List<LeadNote> findByLeadIdOrderByCreatedAtDesc(UUID leadId);
}
