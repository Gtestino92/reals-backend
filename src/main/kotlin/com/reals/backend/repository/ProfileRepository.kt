package com.reals.backend.repository

import com.reals.backend.controller.dto.BootstrapProfile
import com.reals.backend.controller.dto.HomeProfile
import com.reals.backend.domain.Profile
import jakarta.persistence.LockModeType
import org.springframework.data.jpa.repository.EntityGraph
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Lock
import org.springframework.data.jpa.repository.Query
import org.springframework.data.repository.query.Param
import java.util.UUID

interface ProfileRepository : JpaRepository<Profile, UUID> {
    fun findByUserId(userId: UUID): Profile?

    @Query("""
        select new com.reals.backend.controller.dto.BootstrapProfile(p.id, p.userId, p.status, p.countryCode)
        from Profile p where p.userId = :userId
    """)
    fun findBootstrapProfile(@Param("userId") userId: UUID): BootstrapProfile?

    /** Home's own-profile summary without materializing the entity or its gender collection. */
    @Query("""
        select new com.reals.backend.controller.dto.HomeProfile(p.id, p.userId, p.status, p.displayName)
        from Profile p where p.userId = :userId
    """)
    fun findHomeProfile(@Param("userId") userId: UUID): HomeProfile?

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select p from Profile p where p.userId = :userId")
    fun findByUserIdForUpdate(
        @Param("userId") userId: UUID
    ): Profile?

    @EntityGraph(attributePaths = ["lookingForGenders"])
    fun findHomePartnersByUserIdIn(userIds: Collection<UUID>): List<Profile>

    fun findByUserIdIn(userIds: Collection<UUID>): List<Profile>
}
