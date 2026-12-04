package com.oneul.shareroom.account;

import java.util.Optional;
import java.util.UUID;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface AccountRepository extends JpaRepository<Account, UUID> {
    Optional<Account> findByOidcIssuerAndOidcSubject(String oidcIssuer, String oidcSubject);

    @Modifying
    @Query("update Account a set a.displayName = :displayName where a.id = :id")
    int updateDisplayName(@Param("id") UUID id, @Param("displayName") String displayName);

    @Modifying
    @Query(value = """
            INSERT INTO accounts (id, oidc_issuer, oidc_subject, display_name)
            VALUES (:id, :issuer, :subject, :displayName)
            ON CONFLICT (oidc_issuer, oidc_subject) DO NOTHING
            """, nativeQuery = true)
    void insertIfAbsent(@Param("id") UUID id, @Param("issuer") String issuer,
            @Param("subject") String subject, @Param("displayName") String displayName);
}
