package io.github.command1264.invitecode.plugin

import io.github.command1264.invitecode.core.InviteCodeStorage
import io.github.command1264.invitecode.core.RewardActionExecutionContext
import io.github.command1264.invitecode.core.StoredRewardAction
import java.util.UUID

/**
 * Builds the execution context of each Pending Reward Action from that action's own Invitation.
 *
 * A recipient can be the Invitee of one Invitation and the Inviter of others, so the Inviter and
 * Invitee of one evaluated Invitation must never be applied to every pending action.
 */
internal object PendingRewardContexts {
    fun forRecipient(
        store: InviteCodeStorage,
        recipientId: UUID,
        recipientName: String?,
    ): List<Pair<StoredRewardAction, RewardActionExecutionContext>> =
        store.pendingRewardActions(recipientId).map { action ->
            val invitation = action.invitationId?.let(store::invitation)
            val inviterId = invitation?.inviterId ?: action.recipientId.takeIf { action.invitationId == null }
            action to RewardActionExecutionContext(
                recipientId = action.recipientId,
                recipientName = recipientName,
                inviterId = inviterId,
                inviterName = inviterId?.let { store.player(it)?.lastKnownName },
                inviteeId = invitation?.inviteeId,
                inviteeName = invitation?.inviteeId?.let { store.player(it)?.lastKnownName },
            )
        }
}
