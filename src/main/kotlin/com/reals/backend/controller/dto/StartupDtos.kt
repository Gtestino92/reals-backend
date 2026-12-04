package com.reals.backend.controller.dto

import com.reals.backend.domain.ProfileStatus
import java.time.OffsetDateTime
import java.util.UUID

data class BootstrapResponse(
    val account: UserResponse,
    val profile: BootstrapProfile?,
    val legalStatus: LegalStatusResponse?,
    val currentDocuments: CurrentLegalDocumentsResponse?
)

data class BootstrapProfile(val id: UUID, val userId: UUID, val status: ProfileStatus, val countryCode: String)

data class HomeProfile(val id: UUID, val userId: UUID, val status: ProfileStatus, val displayName: String)

data class HomeSnapshotResponse(
    val home: HomeResponse,
    val profile: HomeProfile?,
    val statusBefore: HomeStatusResponse,
    val nextRefreshAt: OffsetDateTime?,
    val reconciled: Boolean
)
