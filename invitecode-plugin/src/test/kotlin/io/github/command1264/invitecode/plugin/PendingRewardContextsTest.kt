package io.github.command1264.invitecode.plugin

import io.github.command1264.invitecode.api.InvitationStatus
import io.github.command1264.invitecode.core.Invitation
import io.github.command1264.invitecode.core.RewardActionStatus
import io.github.command1264.invitecode.core.RewardDeliveryStatus
import io.github.command1264.invitecode.core.StoredPlayer
import io.github.command1264.invitecode.core.StoredRewardAction
import io.github.command1264.invitecode.core.StoredRewardDelivery
import io.github.command1264.invitecode.storage.sql.BlockingOperationGuard
import io.github.command1264.invitecode.storage.sql.SqliteInviteCodeStorage
import io.github.command1264.invitecode.storage.sql.SqliteSchemaMigrator
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.time.Instant
import java.util.UUID

class PendingRewardContextsTest {
    @TempDir lateinit var temporaryDirectory: Path

    @Test
    fun `each pending action uses the Inviter and Invitee of its own Invitation`() {
        val database = temporaryDirectory.resolve("pending-contexts.db")
        val guard = BlockingOperationGuard { }
        val upstream = UUID.fromString("00000000-0000-0000-0000-0000000000c1")
        val middle = UUID.fromString("00000000-0000-0000-0000-0000000000c2")
        val downstream = UUID.fromString("00000000-0000-0000-0000-0000000000c3")
        val start = Instant.parse("2026-09-22T00:00:00Z")
        SqliteSchemaMigrator(database, guard).migrate()
        SqliteInviteCodeStorage.open(database, guard).use { storage ->
            storage.savePlayer(StoredPlayer(upstream, start, "Upstream"))
            storage.savePlayer(StoredPlayer(middle, start, "Middle"))
            storage.savePlayer(StoredPlayer(downstream, start, "Downstream"))
            // Middle is the Invitee of Upstream and also the Inviter of Downstream.
            storage.saveInvitation(
                Invitation(
                    UUID.fromString("10000000-0000-0000-0000-0000000000c2"), upstream, middle,
                    InvitationStatus.CLAIMED, start.plusSeconds(1),
                ),
            )
            val downstreamInvitation = Invitation(
                UUID.fromString("10000000-0000-0000-0000-0000000000c3"), middle, downstream,
                InvitationStatus.CLAIMED, start.plusSeconds(2),
            )
            storage.saveInvitation(downstreamInvitation)
            val delivery = StoredRewardDelivery(
                UUID.fromString("20000000-0000-0000-0000-0000000000c3"), downstreamInvitation.id, "default",
                RewardDeliveryStatus.PENDING, "qualification:${downstreamInvitation.id}:default",
                start.plusSeconds(3), start.plusSeconds(3),
            )
            val inviterAction = StoredRewardAction(
                UUID.fromString("30000000-0000-0000-0000-0000000000c3"), delivery.id, downstreamInvitation.id,
                middle, 0, "MESSAGE", "invite.qualified.inviter", RewardActionStatus.PENDING,
                "${delivery.idempotencyKey}:inviter:0", start.plusSeconds(3), start.plusSeconds(3),
            )
            storage.saveRewardDelivery(delivery, listOf(inviterAction))

            val contexts = PendingRewardContexts.forRecipient(storage, middle, "Middle")

            val (action, context) = contexts.single()
            assertEquals(inviterAction.id, action.id)
            assertEquals(middle, context.inviterId)
            assertEquals("Middle", context.inviterName)
            assertEquals(downstream, context.inviteeId)
            assertEquals("Downstream", context.inviteeName)
        }
    }
}
