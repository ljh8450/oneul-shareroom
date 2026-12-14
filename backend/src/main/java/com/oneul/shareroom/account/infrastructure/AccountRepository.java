package com.oneul.shareroom.account.infrastructure;

import java.util.Optional;
import java.util.UUID;

import com.oneul.shareroom.account.domain.Account;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface AccountRepository extends JpaRepository<Account, UUID> {
    Optional<Account> findByOidcIssuerAndOidcSubject(String oidcIssuer, String oidcSubject);

    @Query(value = """
            SELECT EXISTS (SELECT 1 FROM accounts a WHERE a.id = :id AND a.deleted_at IS NULL
                AND NOT EXISTS (SELECT 1 FROM account_deletion_ledger d WHERE d.account_id = a.id))
            """, nativeQuery = true)
    boolean isActive(@Param("id") UUID id);

    @Query(value = """
            SELECT EXISTS (SELECT 1 FROM account_deletion_ledger
                WHERE identity_hash = account_identity_hash(:issuer, :subject))
            """, nativeQuery = true)
    boolean isDeletedIdentity(@Param("issuer") String issuer, @Param("subject") String subject);

    @Modifying
    @Query(value = "UPDATE accounts SET display_name = :displayName WHERE id = :id AND deleted_at IS NULL", nativeQuery = true)
    int updateDisplayName(@Param("id") UUID id, @Param("displayName") String displayName);

    @Modifying
    @Query(value = """
            INSERT INTO accounts (id, oidc_issuer, oidc_subject, display_name, guide_pending)
            VALUES (:id, :issuer, :subject, :displayName, TRUE)
            ON CONFLICT (oidc_issuer, oidc_subject) DO NOTHING
            """, nativeQuery = true)
    void insertIfAbsent(@Param("id") UUID id, @Param("issuer") String issuer,
            @Param("subject") String subject, @Param("displayName") String displayName);

    @Modifying
    @Query(value = """
            UPDATE accounts SET guide_pending = FALSE
            WHERE id = :id AND deleted_at IS NULL AND guide_pending
            """, nativeQuery = true)
    int claimGuide(@Param("id") UUID id);
}
