package io.github.command1264.invitecode.core

import io.github.command1264.invitecode.api.InvitationStatus
import io.github.command1264.invitecode.api.QualificationConditionContext
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

abstract class StorageContractTest {
    protected abstract fun withStorage(test: (InviteCodeStorage) -> Unit)

    @Test
    fun `player identity and unique login days survive storage operations`() = withStorage { storage ->
        val id = UUID.randomUUID()
        val firstSeen = Instant.parse("2026-09-22T00:00:00Z")
        storage.savePlayer(StoredPlayer(id, firstSeen, "Original"))
        storage.savePlayer(StoredPlayer(id, firstSeen.plusSeconds(5), "Latest"))
        storage.recordLoginDay(id, LocalDate.parse("2026-09-22"))
        storage.recordLoginDay(id, LocalDate.parse("2026-09-22"))
        assertEquals(StoredPlayer(id, firstSeen, "Latest"), storage.player(id))
        assertEquals(1, storage.loginDays(id))
    }

    @Test
    fun `reward state and transition history are durable`() = withStorage { storage ->
        val recipient = UUID.randomUUID()
        val now = Instant.parse("2026-09-22T00:00:00Z")
        val deliveryId = UUID.randomUUID()
        val actionId = UUID.randomUUID()
        storage.savePlayer(StoredPlayer(recipient, now))
        val delivery = StoredRewardDelivery(
            deliveryId, null, "first-milestone", RewardDeliveryStatus.PENDING,
            "milestone:$recipient:1:first-milestone", now, now,
        )
        val action = StoredRewardAction(
            actionId, deliveryId, null, recipient, 0, "MESSAGE", "hello",
            RewardActionStatus.PENDING, "${delivery.idempotencyKey}:0", now, now,
        )
        storage.saveRewardDelivery(delivery, listOf(action))
        assertEquals(delivery, storage.rewardDelivery(deliveryId))
        assertEquals(listOf(action), storage.rewardActions(deliveryId))
        storage.saveRewardAction(action.copy(status = RewardActionStatus.PROCESSING, updatedAt = now.plusSeconds(1)))
        assertEquals(1, storage.recoverInterruptedRewardActions(now.plusSeconds(2)))
        assertEquals(RewardActionStatus.UNCERTAIN, storage.rewardAction(actionId)?.status)
        assertEquals(3, storage.rewardActionTransitions(actionId).size)
    }

    @Test
    fun `re-reaching a delivered milestone after an Unlink still qualifies without a second milestone`() =
        withStorage { storage ->
            val inviter = UUID.fromString("00000000-0000-0000-0000-0000000000a1")
            val first = UUID.fromString("00000000-0000-0000-0000-0000000000a2")
            val second = UUID.fromString("00000000-0000-0000-0000-0000000000a3")
            val start = Instant.parse("2026-09-22T00:00:00Z")
            listOf(inviter, first, second).forEach { storage.savePlayer(StoredPlayer(it, start)) }
            val firstInvitation = Invitation(
                UUID.fromString("10000000-0000-0000-0000-0000000000a2"), inviter, first,
                InvitationStatus.CLAIMED, start.plusSeconds(10),
            )
            val secondInvitation = Invitation(
                UUID.fromString("10000000-0000-0000-0000-0000000000a3"), inviter, second,
                InvitationStatus.CLAIMED, start.plusSeconds(20),
            )
            storage.saveInvitation(firstInvitation)
            storage.saveInvitation(secondInvitation)
            val service = QualificationRewardService(
                storage,
                QualificationEvaluator(QualificationProviderRegistry(BuiltInQualificationProviders.create())),
            )
            val policy = QualificationPolicyParser.parse(
                "new-player",
                mapOf(
                    "any-of" to listOf(
                        mapOf("all-of" to listOf(mapOf("type" to "PLAY_TIME", "at-least" to "30m"))),
                    ),
                ),
            )
            val rewards = RewardConfigurationParser.parse(
                mapOf(
                    "config-version" to 1,
                    "qualification-rewards" to emptyMap<String, Any>(),
                    "milestone-rewards" to mapOf(
                        "first-qualified" to mapOf(
                            "at" to 1,
                            "inviter" to listOf(mapOf("type" to "MESSAGE", "message" to "invite.milestone")),
                        ),
                    ),
                ),
            )
            fun qualify(invitation: Invitation, at: Instant) = service.reevaluate(
                invitation.id,
                policy,
                QualificationConditionContext(
                    invitation.id, invitation.inviterId, invitation.inviteeId, invitation.claimedAt, at,
                    playTime = Duration.ofMinutes(30),
                ),
                rewards,
            )

            val firstResult = qualify(firstInvitation, start.plusSeconds(100))
            val milestone = firstResult.rewardPlans.single { it.delivery.rewardId == "first-qualified" }.delivery
            storage.saveAuditedInvitationTransition(
                storage.invitation(firstInvitation.id)!!.adminUnlink(
                    InvitationAdministrationContext(
                        UUID.fromString("40000000-0000-0000-0000-0000000000a2"),
                        "console", "Unlink a qualified Invitation", start.plusSeconds(200),
                    ),
                ),
            )
            assertEquals(0, storage.qualifiedInvitationCount(inviter))

            val secondResult = qualify(secondInvitation, start.plusSeconds(300))

            assertEquals(QualificationEvaluationStatus.QUALIFIED, secondResult.qualification.status)
            assertEquals(InvitationStatus.QUALIFIED, storage.invitation(secondInvitation.id)?.status)
            assertTrue(secondResult.rewardPlans.none { it.delivery.rewardId == "first-qualified" })
            assertEquals(milestone, storage.rewardDelivery(milestone.id))
        }

    @Test
    fun `Eligibility Reset is refused while the player still has a Claimed Invitation`() = withStorage { storage ->
        val inviter = UUID.fromString("00000000-0000-0000-0000-0000000000b1")
        val invitee = UUID.fromString("00000000-0000-0000-0000-0000000000b2")
        val start = Instant.parse("2026-09-22T00:00:00Z")
        listOf(inviter, invitee).forEach { storage.savePlayer(StoredPlayer(it, start)) }
        storage.saveInvitation(
            Invitation(
                UUID.fromString("10000000-0000-0000-0000-0000000000b2"), inviter, invitee,
                InvitationStatus.CLAIMED, start.plusSeconds(10),
            ),
        )
        val before = storage.claimState(invitee)
        val auditRecordId = UUID.fromString("40000000-0000-0000-0000-0000000000b2")
        val reset = before.adminResetEligibility(
            InvitationAdministrationContext(auditRecordId, "console", "Reset without Unlink", start.plusSeconds(60)),
        )

        assertThrows(RuntimeException::class.java) { storage.saveAuditedClaimStateTransition(reset) }

        assertEquals(before, storage.claimState(invitee))
        assertNull(storage.auditRecord(auditRecordId))
    }
}
