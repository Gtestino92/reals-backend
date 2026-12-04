package com.reals.backend.integration.postgres

import com.reals.backend.config.security.hasNoStore
import com.reals.backend.domain.Gender
import com.reals.backend.domain.ProfileStatus
import com.reals.backend.service.LegalDocumentService
import com.reals.backend.service.photo.ProfilePhotoService
import java.time.OffsetDateTime
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.mockito.Mockito.clearInvocations
import org.mockito.Mockito.verifyNoInteractions
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken
import org.springframework.security.core.authority.SimpleGrantedAuthority
import org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication
import org.springframework.test.context.TestPropertySource
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import org.springframework.transaction.support.TransactionTemplate
import tools.jackson.databind.ObjectMapper

@AutoConfigureMockMvc
@TestPropertySource(properties = [
    "legal.documents[0].type=TERMS_OF_USE",
    "legal.documents[0].version=2026-07-01-test",
    "legal.documents[0].url=https://example.test/terms",
    "legal.documents[0].content-sha256=ff9fe114707d5bc600e3e7be9f48060f6507215784d6b6357f89317c0b965405",
    "legal.documents[0].required-action=ACCEPTED",
    "legal.documents[1].type=PRIVACY_NOTICE",
    "legal.documents[1].version=2026-07-01-test",
    "legal.documents[1].url=https://example.test/privacy",
    "legal.documents[1].content-sha256=d71901f8357a8d5923eef8c174f8c0eef90cbcbbc581b20cc926a74da6c4fe0c",
    "legal.documents[1].required-action=ACKNOWLEDGED",
    "spring.jpa.properties.hibernate.session_factory.statement_inspector=com.reals.backend.integration.postgres.SnapshotSqlInspector"
])
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class StartupReadsPostgresIT : PostgresITBase() {
    @MockitoSpyBean private lateinit var photos: ProfilePhotoService
    @Autowired private lateinit var mvc: MockMvc
    @Autowired private lateinit var mapper: ObjectMapper
    @Autowired private lateinit var manager: PlatformTransactionManager
    @Autowired private lateinit var legal: LegalDocumentService

    private fun read(id: UUID, path: String) = mapper.readTree(
        mvc.perform(get(path).with(authentication(UsernamePasswordAuthenticationToken(
            id.toString(), null, listOf(SimpleGrantedAuthority("ROLE_USER"))
        )))).andExpect(status().isOk).andExpect(hasNoStore()).andReturn().response.contentAsByteArray
    )

    @Test
    fun bootstrapAndSnapshotReuseOwnerAndLegalSamples() {
        val id = TransactionTemplate(manager).execute {
            createActiveProfile("owner@example.com", "Owner", Gender.FEMALE, setOf(Gender.MALE))
        }!!
        val profile = profileRepository.findByUserId(id)!!
        for (state in ProfileStatus.entries) {
            jdbcTemplate.update("update profiles set status = ? where user_id = ?", state.name, id)
            clearInvocations(photos)
            val statements = mutableListOf<String>()
            SnapshotSqlInspector.observer.set { statements.add(it) }
            val result = try { read(id, "/api/me/bootstrap") } finally { SnapshotSqlInspector.observer.remove() }
            verifyNoInteractions(photos)
            assertFalse(statements.any { it.contains("profile_photos") })
            assertEquals(id.toString(), result["account"]["id"].asString())
            assertEquals(profile.id.toString(), result["profile"]["id"].asString())
            assertEquals(id.toString(), result["profile"]["userId"].asString())
            assertEquals("AR", result["profile"]["countryCode"].asString())
            assertEquals(state.name, result["profile"]["status"].asString())
            assertFalse(result["legalStatus"]["requirementsSatisfied"].asBoolean())
            assertEquals(read(id, "/api/me/legal-status"), result["legalStatus"])
            assertEquals(read(id, "/api/legal/documents/current"), result["currentDocuments"])
            val snapshot = read(id, "/api/me/home/snapshot")
            assertEquals(read(id, "/api/me/home"), snapshot["home"])
            assertEquals(state.name, snapshot["home"]["profileStatus"].asString())
            assertEquals(state.name, snapshot["profile"]["status"].asString())
            assertEquals(profile.id.toString(), snapshot["profile"]["id"].asString())
            assertEquals(id.toString(), snapshot["profile"]["userId"].asString())
            assertEquals("Owner", snapshot["profile"]["displayName"].asString())
        }
        legal.currentDocuments().forEach { legal.recordAction(id, it.type, it.version, it.requiredAction) }
        assertTrue(read(id, "/api/me/bootstrap")["legalStatus"]["requirementsSatisfied"].asBoolean())
        userService.deleteUser(id)
        val recoveryQueries = mutableListOf<String>()
        SnapshotSqlInspector.observer.set { recoveryQueries.add(it) }
        val recovery = try {
            read(id, "/api/me/bootstrap")
        } finally {
            SnapshotSqlInspector.observer.remove()
        }
        assertFalse(recoveryQueries.any { it.contains("profiles") || it.contains("user_legal_document_actions") })
        assertEquals(read(id, "/api/me"), recovery["account"])
        listOf("profile", "legalStatus", "currentDocuments").forEach { assertTrue(recovery[it].isNull) }
    }

    @Test
    fun invalidationDuringProjectionPreservesNewerDatabaseState() {
        val id = userService.createUser("snapshot@example.com").id
        assertTrue(read(id, "/api/me/bootstrap")["profile"].isNull)
        val initial = read(id, "/api/me/home/snapshot")
        assertTrue(initial["reconciled"].asBoolean())
        assertEquals(0L, initial["statusBefore"]["version"].asLong())
        assertTrue(initial["profile"].isNull)

        val baseline = OffsetDateTime.now().withNano(0).plusHours(2)
        val newer = baseline.minusHours(1)
        homeStatusService.scheduleNextRefreshAt(id, baseline)
        var invalidated = false
        SnapshotSqlInspector.observer.set { sql ->
            if (!invalidated && sql.contains("from profiles ")) {
                invalidated = true
                CompletableFuture.runAsync {
                    TransactionTemplate(manager).executeWithoutResult {
                        homeStatusService.invalidate(id, "concurrent")
                        homeStatusService.scheduleNextRefreshAt(id, newer)
                    }
                }.get(10, TimeUnit.SECONDS)
            }
        }
        val snapshot = try { read(id, "/api/me/home/snapshot") } finally { SnapshotSqlInspector.observer.remove() }
        assertTrue(invalidated)
        assertFalse(snapshot["reconciled"].asBoolean())
        assertEquals(0L, snapshot["statusBefore"]["version"].asLong())
        assertFalse(snapshot["statusBefore"]["dirty"].asBoolean())
        assertEquals(baseline.toInstant(), OffsetDateTime.parse(snapshot["statusBefore"]["nextRefreshAt"].asString()).toInstant())
        assertTrue(snapshot["nextRefreshAt"].isNull)
        val persisted = homeStatusService.getOrCreateStatus(id)
        assertEquals(1L, persisted.version)
        assertTrue(persisted.dirty)
        assertEquals(newer.toInstant(), persisted.nextRefreshAt!!.toInstant())
    }
}
