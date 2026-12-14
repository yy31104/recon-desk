package dev.recondesk;

import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.Instant;
import java.time.LocalDate;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.repository.Repository;

@Entity
@Table(name = "investigations")
class Investigation {
    @Id UUID id;
    UUID workspace;
    UUID provider;
    String scope;
    String category;
    String objectId;
    String field;
    LocalDate windowDate;
    Instant createdAt;
    @Enumerated(EnumType.STRING) InvestigationState state;
    String owner;
    int version;
}

record CaseSummary(UUID id, UUID provider, String scope, String category, String objectId,
                   String field, LocalDate windowDate, Instant createdAt,
                   InvestigationState state, String owner, int version) {}

interface CaseSummaries extends Repository<Investigation, UUID> {
    Optional<CaseSummary> findByWorkspaceAndId(UUID workspace, UUID id);
}
