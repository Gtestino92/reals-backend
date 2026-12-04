package com.reals.backend.controller

import com.reals.backend.config.security.ClientIpResolver
import com.reals.backend.config.security.authentication.FirebasePrincipal
import com.reals.backend.config.security.currentuser.CurrentUserAuthContext
import com.reals.backend.config.security.currentuser.CurrentUserId
import com.reals.backend.controller.dto.BootstrapResponse
import com.reals.backend.controller.dto.CurrentLegalDocumentResponse
import com.reals.backend.controller.dto.CurrentLegalDocumentsResponse
import com.reals.backend.controller.dto.HomePendingStateResponse
import com.reals.backend.controller.dto.HomeResponse
import com.reals.backend.controller.dto.HomeSnapshotResponse
import com.reals.backend.controller.dto.HomeStatusResponse
import com.reals.backend.controller.dto.LegalStatusResponse
import com.reals.backend.controller.dto.UserResponse
import com.reals.backend.domain.UserStatus
import com.reals.backend.service.HomeStatusService
import com.reals.backend.service.LegalDocumentService
import com.reals.backend.service.MeHomeService
import com.reals.backend.service.ProfileService
import com.reals.backend.service.UserService
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.security.core.Authentication
import org.springframework.web.bind.annotation.DeleteMapping
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RestController
import java.time.OffsetDateTime
import java.util.UUID

@RestController
class MeController(
    private val profileService: ProfileService,
    private val legalService: LegalDocumentService,
    private val userService: UserService,
    private val meHomeService: MeHomeService,
    private val homeStatusService: HomeStatusService,
    private val clientIpResolver: ClientIpResolver
) {

    @GetMapping("/api/me")
    fun getMe(
        @CurrentUserId userId: UUID
    ): ResponseEntity<UserResponse> {
        val user = userService.findByIdOrThrow(
            userId = userId
        )
        return ResponseEntity.ok(
            UserResponse.from(user)
        )
    }

    @GetMapping("/api/me/bootstrap")
    fun bootstrap(@CurrentUserId userId: UUID): BootstrapResponse {
        val user = userService.findByIdOrThrow(userId)
        val account = UserResponse.from(user)
        if (user.status == UserStatus.DELETED) return BootstrapResponse(account, null, null, null)

        val status = legalService.getStatus(userId)
        return BootstrapResponse(
            account = account,
            profile = profileService.findBootstrapProfile(userId),
            legalStatus = LegalStatusResponse.from(status),
            currentDocuments = CurrentLegalDocumentsResponse(
                status.documents.map { CurrentLegalDocumentResponse.from(it.document) }
            )
        )
    }

    @GetMapping("/api/me/home")
    fun getHome(
        @CurrentUserId userId: UUID
    ): ResponseEntity<HomeResponse> = ResponseEntity.ok(buildSnapshot(userId).home)

    @GetMapping("/api/me/home/snapshot")
    fun snapshot(@CurrentUserId userId: UUID): HomeSnapshotResponse = buildSnapshot(userId)

    private fun buildSnapshot(userId: UUID): HomeSnapshotResponse {
        val statusBefore = sampleStatus(userId)
        val projection = meHomeService.getHomeProjection(userId = userId)
        val reconciled = homeStatusService.reconcileAfterFullHomeIfVersionStill(
            userId = userId,
            expectedVersion = statusBefore.version,
            nextRefreshAt = projection.nextRefreshAt
        )
        return HomeSnapshotResponse(projection.home, projection.profile, statusBefore, projection.nextRefreshAt, reconciled)
    }

    @GetMapping("/api/me/home/status")
    fun getHomeStatus(
        @CurrentUserId userId: UUID
    ): ResponseEntity<HomeStatusResponse> = ResponseEntity.ok(sampleStatus(userId))

    private fun sampleStatus(userId: UUID): HomeStatusResponse {
        val status = homeStatusService.getOrCreateStatus(userId = userId)
        return HomeStatusResponse(
            version = status.version,
            dirty = status.dirty,
            nextRefreshAt = status.nextRefreshAt,
            serverTime = OffsetDateTime.now()
        )
    }

    @GetMapping("/api/me/home/pending")
    fun getHomePending(
        @CurrentUserId userId: UUID
    ): ResponseEntity<HomePendingStateResponse> =
        ResponseEntity.ok(
            meHomeService.getPendingHomeState(userId = userId)
        )

    @DeleteMapping("/api/me")
    fun deleteMe(
        @CurrentUserId userId: UUID
    ): ResponseEntity<Void> {
        userService.deleteUser(
            userId = userId
        )
        return ResponseEntity.ok().build()
    }

    @PostMapping("/api/me/reactivation")
    fun reactivateMe(
        @CurrentUserId userId: UUID
    ): ResponseEntity<UserResponse> {
        val user = userService.reactivateUser(
            userId = userId
        )
        return ResponseEntity.ok(
            UserResponse.from(user)
        )
    }

    @PostMapping("/api/me/deletion/finalization")
    fun finalizeDeletionNow(
        @CurrentUserId userId: UUID
    ): ResponseEntity<UserResponse> {
        val user = userService.finalizeAccountDeletionNow(
            userId = userId
        )
        return ResponseEntity.ok(
            UserResponse.from(user)
        )
    }

    @PostMapping("/api/me/provision")
    fun provisionMe(
        authentication: Authentication,
        request: jakarta.servlet.http.HttpServletRequest
    ): ResponseEntity<UserResponse> {
        val principal = authentication.principal

        if (principal is String) {
            val user = userService.findByIdOrThrow(
                userId = UUID.fromString(principal)
            )
            return ResponseEntity.ok(
                UserResponse.from(user)
            )
        }

        if (principal is CurrentUserAuthContext) {
            val user = userService.findByIdOrThrow(
                userId = principal.userId
            )
            return ResponseEntity.ok(
                UserResponse.from(user)
            )
        }

        val firebasePrincipal = principal as? FirebasePrincipal
            ?: throw IllegalStateException("Firebase principal is required")

        val user = userService.provisionFromFirebase(
            firebaseUid = firebasePrincipal.uid,
            email = firebasePrincipal.email,
            emailVerified = firebasePrincipal.emailVerified,
            signInProvider = firebasePrincipal.signInProvider,
            remoteAddr = clientIpResolver.resolve(request)
        )

        return ResponseEntity.status(HttpStatus.CREATED).body(
            UserResponse.from(user)
        )
    }
}
