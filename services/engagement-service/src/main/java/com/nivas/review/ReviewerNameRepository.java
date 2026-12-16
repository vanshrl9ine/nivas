package com.nivas.review;

import java.util.Collection;
import java.util.List;
import java.util.UUID;

import org.springframework.data.jpa.repository.JpaRepository;

public interface ReviewerNameRepository extends JpaRepository<ReviewerName, UUID> {

    List<ReviewerName> findByUserIdIn(Collection<UUID> userIds);
}
