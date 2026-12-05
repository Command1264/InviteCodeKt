package io.github.command1264.invitecode.storage.sql

import io.github.command1264.invitecode.core.StoredPlayer
import io.github.command1264.invitecode.core.InviteCode
import io.github.command1264.invitecode.core.InviteCodeFormats
import io.github.command1264.invitecode.core.InviteCodeGenerator
import io.github.command1264.invitecode.core.InviteCodeLifecycleService
import io.github.command1264.invitecode.core.ClaimEligibilityPolicy
import io.github.command1264.invitecode.core.ClaimConfirmation
import io.github.command1264.invitecode.core.InvitationClaimResult
import io.github.command1264.invitecode.core.InvitationClaimService
import io.github.command1264.invitecode.core.AuditRecord
import io.github.command1264.invitecode.core.AuditedInvitationTransition
import io.github.command1264.invitecode.core.InvitationAdministrationContext
import io.github.command1264.invitecode.core.PlayerClaimState
import io.github.command1264.invitecode.core.PlayerNetworkHash
import io.github.command1264.invitecode.core.MatchingNetworkAction
import io.github.command1264.invitecode.core.Invitation
import io.github.command1264.invitecode.core.InvitationAuditAction
import io.github.command1264.invitecode.core.InvitationAuditDetails
import io.github.command1264.invitecode.core.InviterInvitationStats
import io.github.command1264.invitecode.core.QualificationFact
import io.github.command1264.invitecode.core.QualificationFactOutcome
import io.github.command1264.invitecode.core.RewardActionStatus
import io.github.command1264.invitecode.core.StoredRewardAction
import io.github.command1264.invitecode.core.StoredRewardDelivery
import io.github.command1264.invitecode.core.RewardDeliveryStatus
import io.github.command1264.invitecode.core.RewardAdministrationContext
import io.github.command1264.invitecode.core.RewardBacklogCounts
import io.github.command1264.invitecode.core.QualificationRewardDefinition
import io.github.command1264.invitecode.core.RewardActionDefinition
import io.github.command1264.invitecode.core.RewardActionType
import io.github.command1264.invitecode.core.RewardDeliveryPlanner
import io.github.command1264.invitecode.core.UncertainRewardActionResolution
import io.github.command1264.invitecode.api.InvitationStatus
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.nio.file.Files
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Proxy
import java.sql.Connection
import java.sql.SQLException
import java.sql.Statement
import java.time.Instant
import java.time.LocalDate
import java.time.Duration
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class SqliteInviteCodeStorageTest {
    @TempDir
    lateinit var temporaryDirectory: Path

    @Test
    fun `explicit migration creates current schema and player survives reopen`() {
        val database = temporaryDirectory.resolve("invitecode.db")
        val offMainThread = BlockingOperationGuard { }
        val player = StoredPlayer(
            id = UUID.fromString("00000000-0000-0000-0000-000000000001"),
            firstSeenAt = Instant.parse("2026-09-22T00:00:00Z"),
            lastKnownName = "Command1264",
        )

        SqliteSchemaMigrator(database, offMainThread).migrate()
        SqliteInviteCodeStorage.open(database, offMainThread).use { storage ->
            storage.savePlayer(player)
        }

        SqliteInviteCodeStorage.open(database, offMainThread).use { reopened ->
            assertEquals(player, reopened.player(player.id))
        }
    }

    @Test
    fun `player upsert preserves the initial First Seen At`() {
        val database = temporaryDirectory.resolve("first-seen.db")
        val offMainThread = BlockingOperationGuard { }
        val playerId = UUID.fromString("00000000-0000-0000-0000-000000000009")
        SqliteSchemaMigrator(database, offMainThread).migrate()

        SqliteInviteCodeStorage.open(database, offMainThread).use { storage ->
            storage.savePlayer(StoredPlayer(playerId, Instant.parse("2026-09-22T02:00:00Z"), "NewName"))
            storage.savePlayer(StoredPlayer(playerId, Instant.parse("2026-09-22T02:00:00.100Z"), "LatestName"))

            assertEquals(
                StoredPlayer(playerId, Instant.parse("2026-09-22T02:00:00Z"), "LatestName"),
                storage.player(playerId),
            )
        }
    }

    @Test
    fun `login days count unique calendar dates`() {
        val database = temporaryDirectory.resolve("login-days.db")
        val guard = BlockingOperationGuard { }
        val player = StoredPlayer(UUID.randomUUID(), Instant.EPOCH, "Player")
        SqliteSchemaMigrator(database, guard).migrate()

        SqliteInviteCodeStorage.open(database, guard).use { storage ->
            storage.savePlayer(player)
            storage.recordLoginDay(player.id, LocalDate.parse("2026-09-21"))
            storage.recordLoginDay(player.id, LocalDate.parse("2026-09-21"))
            storage.recordLoginDay(player.id, LocalDate.parse("2026-09-22"))

            assertEquals(2, storage.loginDays(player.id))
        }
    }

    @Test
    fun `assigning an Invite Code makes the player an Inviter immediately`() {
        val database = temporaryDirectory.resolve("inviter-role.db")
        val guard = BlockingOperationGuard { }
        val player = StoredPlayer(UUID.randomUUID(), Instant.EPOCH, "Inviter")
        SqliteSchemaMigrator(database, guard).migrate()

        SqliteInviteCodeStorage.open(database, guard).use { storage ->
            storage.savePlayer(player)
            InviteCodeLifecycleService(storage, InviteCodeGenerator {
                InviteCode.parse("ABCDEF", InviteCodeFormats.colorHex)
            }, 1).assign(player.id, Instant.EPOCH)

            assertEquals(true, storage.claimState(player.id).isInviter)
        }
    }

    @Test
    fun `qualification and reward plans commit atomically`() {
        val database = temporaryDirectory.resolve("qualification-rewards.db")
        val guard = BlockingOperationGuard { }
        val inviter = StoredPlayer(UUID.randomUUID(), Instant.EPOCH, "Inviter")
        val invitee = StoredPlayer(UUID.randomUUID(), Instant.EPOCH, "Invitee")
        val claimed = Invitation(UUID.randomUUID(), inviter.id, invitee.id, InvitationStatus.CLAIMED, Instant.EPOCH)
        val qualified = claimed.qualify(Instant.EPOCH.plusSeconds(1), "new-player", "revision")
        val fact = QualificationFact(
            UUID.randomUUID(), claimed.id, "new-player", "revision", "play-time",
            QualificationFactOutcome.SATISFIED, Instant.EPOCH.plusSeconds(1),
        )
        val plan = RewardDeliveryPlanner.planQualification(
            QualificationRewardDefinition(
                "default",
                listOf(RewardActionDefinition(RewardActionType.MESSAGE, "invite.qualified.inviter")),
                emptyList(),
            ),
            qualified,
        )
        SqliteSchemaMigrator(database, guard).migrate()

        SqliteInviteCodeStorage.open(database, guard).use { storage ->
            storage.savePlayer(inviter)
            storage.savePlayer(invitee)
            storage.saveInvitation(claimed)
            storage.saveQualifiedInvitationWithRewards(qualified, listOf(fact), listOf(plan))

            assertEquals(InvitationStatus.QUALIFIED, storage.invitation(claimed.id)?.status)
            assertEquals(listOf(fact), storage.qualificationFacts(claimed.id))
            assertEquals(plan.delivery, storage.rewardDelivery(plan.delivery.id))
            assertEquals(plan.actions, storage.rewardActions(plan.delivery.id))
        }
    }

    @Test
    fun `atomic qualification rejects facts from another policy revision`() {
        val database = temporaryDirectory.resolve("qualification-fact-mismatch.db")
        val guard = BlockingOperationGuard { }
        val inviter = StoredPlayer(UUID.randomUUID(), Instant.EPOCH)
        val invitee = StoredPlayer(UUID.randomUUID(), Instant.EPOCH)
        val claimed = Invitation(UUID.randomUUID(), inviter.id, invitee.id, InvitationStatus.CLAIMED, Instant.EPOCH)
        val qualified = claimed.qualify(Instant.EPOCH.plusSeconds(1), "policy", "revision")
        val mismatched = QualificationFact(
            UUID.randomUUID(), claimed.id, "other-policy", "revision", "condition",
            QualificationFactOutcome.SATISFIED, Instant.EPOCH.plusSeconds(1),
        )
        SqliteSchemaMigrator(database, guard).migrate()

        SqliteInviteCodeStorage.open(database, guard).use { storage ->
            storage.savePlayer(inviter)
            storage.savePlayer(invitee)
            storage.saveInvitation(claimed)

            assertThrows<IllegalArgumentException> {
                storage.saveQualifiedInvitationWithRewards(qualified, listOf(mismatched), emptyList())
            }
            assertEquals(InvitationStatus.CLAIMED, storage.invitation(claimed.id)?.status)
        }
    }

    @Test
    fun `thread guard rejects migration before database IO begins`() {
        val database = temporaryDirectory.resolve("main-thread.db")
        val guard = BlockingOperationGuard.rejectingServerMainThread { true }

        val error = assertThrows<IllegalStateException> {
            SqliteSchemaMigrator(database, guard).migrate()
        }

        assertEquals(
            "SQL storage cannot run on the server main thread\n" +
                "schedule the operation on a dedicated storage executor.",
            error.message,
        )
        assertEquals(false, Files.exists(database))
    }

    @Test
    fun `migration list must already be ordered and contiguous`() {
        val database = temporaryDirectory.resolve("unordered-migrations.db")
        val reversed = SqliteSchemaMigrator.DEFAULT_MIGRATIONS.reversed()

        val error = assertThrows<SqliteStorageException> {
            SqliteSchemaMigrator(database, BlockingOperationGuard { }, reversed).migrate()
        }

        assertEquals(true, error.message!!.contains("transaction was rolled back"))
        assertEquals(true, error.cause!!.message!!.contains("contiguous"))
    }

    @Test
    fun `failed migration rolls back schema version and preserves existing data`() {
        val database = temporaryDirectory.resolve("migration-failure.db")
        val offMainThread = BlockingOperationGuard { }
        val player = StoredPlayer(
            id = UUID.fromString("00000000-0000-0000-0000-000000000002"),
            firstSeenAt = Instant.parse("2026-09-22T01:00:00Z"),
        )
        SqliteSchemaMigrator(database, offMainThread).migrate()
        SqliteInviteCodeStorage.open(database, offMainThread).use { it.savePlayer(player) }
        val brokenMigration = SqliteSchemaMigration(
            version = SqliteSchemaMigrator.currentVersion + 1,
            description = "Intentionally broken test migration",
            statements = listOf(
                "CREATE TABLE should_be_rolled_back(value TEXT)",
                "THIS IS NOT VALID SQL",
            ),
        )

        val error = assertThrows<SqliteStorageException> {
            SqliteSchemaMigrator(
                database = database,
                blockingOperationGuard = offMainThread,
                migrations = SqliteSchemaMigrator.DEFAULT_MIGRATIONS + brokenMigration,
            ).migrate()
        }

        assertEquals(true, error.message!!.contains("transaction was rolled back"))
        SqliteInviteCodeStorage.open(database, offMainThread).use { reopened ->
            assertEquals(player, reopened.player(player.id))
        }
        connect(database).use { connection ->
            assertEquals(SqliteSchemaMigrator.currentVersion, readSchemaVersion(connection))
            val tableCount = connection.prepareStatement(
                "SELECT COUNT(*) FROM sqlite_master WHERE type = 'table' AND name = 'should_be_rolled_back'",
            ).use { statement ->
                statement.executeQuery().use { result ->
                    result.next()
                    result.getInt(1)
                }
            }
            assertEquals(0, tableCount)
        }
    }

    @Test
    fun `rollback failure leaves auto commit disabled and reports uncertain database state`() {
        val database = temporaryDirectory.resolve("migration-rollback-failure.db")
        val delegate = connect(database)
        val autoCommitValues = mutableListOf<Boolean>()
        val connection = Proxy.newProxyInstance(
            Connection::class.java.classLoader,
            arrayOf(Connection::class.java),
        ) { _, method, arguments ->
            when (method.name) {
                "rollback" -> throw SQLException("simulated rollback failure")
                "setAutoCommit" -> autoCommitValues += arguments!![0] as Boolean
            }
            try {
                method.invoke(delegate, *(arguments ?: emptyArray()))
            } catch (error: InvocationTargetException) {
                throw error.targetException
            }
        } as Connection
        val migrations = listOf(
            SqliteSchemaMigration(
                1,
                "Intentionally fail after changing schema",
                listOf("CREATE TABLE partial_change(value TEXT)", "INVALID SQL"),
            ),
        )

        try {
            val error = assertThrows<SqliteStorageException> {
                SqliteSchemaMigrator(database, BlockingOperationGuard { }, migrations).migrate(connection)
            }

            assertEquals(true, error.message!!.contains("database state is uncertain"))
            assertEquals(listOf(false), autoCommitValues)
            assertEquals("simulated rollback failure", error.suppressed.single().message)
        } finally {
            delegate.close()
        }
    }

    @Test
    fun `Reward transition migration backfills existing version four records`() {
        val database = temporaryDirectory.resolve("reward-transition-backfill.db")
        val guard = BlockingOperationGuard { }
        val recipientId = UUID.fromString("00000000-0000-0000-0000-0000000000a1")
        val deliveryId = UUID.fromString("31000000-0000-0000-0000-0000000000a1")
        val actionId = UUID.fromString("30000000-0000-0000-0000-0000000000a1")
        SqliteSchemaMigrator(database, guard, SqliteSchemaMigrator.DEFAULT_MIGRATIONS.take(4)).migrate()
        connect(database).use { connection ->
            connection.prepareStatement(
                "INSERT INTO invitecode_players(player_id, first_seen_at) VALUES (?, ?)",
            ).use { statement ->
                statement.setString(1, recipientId.toString())
                statement.setString(2, Instant.EPOCH.toString())
                statement.executeUpdate()
            }
            connection.prepareStatement(
                """
                INSERT INTO invitecode_reward_deliveries(
                    delivery_id, reward_id, status, idempotency_key, created_at, updated_at
                ) VALUES (?, 'legacy-reward', 'PENDING', 'legacy-delivery', ?, ?)
                """.trimIndent(),
            ).use { statement ->
                statement.setString(1, deliveryId.toString())
                statement.setString(2, Instant.EPOCH.toString())
                statement.setString(3, Instant.EPOCH.toString())
                statement.executeUpdate()
            }
            connection.prepareStatement(
                """
                INSERT INTO invitecode_reward_actions(
                    action_id, reward_delivery_id, recipient_id, position, action_type, payload,
                    status, idempotency_key, created_at, updated_at
                ) VALUES (?, ?, ?, 0, 'message', 'welcome', 'PENDING', 'legacy-action', ?, ?)
                """.trimIndent(),
            ).use { statement ->
                statement.setString(1, actionId.toString())
                statement.setString(2, deliveryId.toString())
                statement.setString(3, recipientId.toString())
                statement.setString(4, Instant.EPOCH.toString())
                statement.setString(5, Instant.EPOCH.toString())
                statement.executeUpdate()
            }
        }

        assertEquals(SqliteSchemaMigrator.currentVersion, SqliteSchemaMigrator(database, guard).migrate())

        SqliteInviteCodeStorage.open(database, guard).use { storage ->
            assertEquals(
                listOf(RewardDeliveryStatus.PENDING),
                storage.rewardDeliveryTransitions(deliveryId).map { it.currentStatus },
            )
            assertEquals(
                listOf(RewardActionStatus.PENDING),
                storage.rewardActionTransitions(actionId).map { it.currentStatus },
            )
        }
    }

    @Test
    fun `opening an unmigrated database gives an actionable error`() {
        val database = temporaryDirectory.resolve("unmigrated.db")

        val error = assertThrows<SqliteStorageException> {
            SqliteInviteCodeStorage.open(database, BlockingOperationGuard { })
        }

        assertEquals(true, error.message!!.contains("run the explicit schema migration"))
    }

    @Test
    fun `active and retired invite codes survive reopen without becoming reusable`() {
        val database = temporaryDirectory.resolve("invite-codes.db")
        val offMainThread = BlockingOperationGuard { }
        val inviterId = UUID.fromString("00000000-0000-0000-0000-000000000003")
        val initial = InviteCode.parse("A25981", InviteCodeFormats.colorHex)
        val replacement = InviteCode.parse("0B35E7", InviteCodeFormats.colorHex)
        SqliteSchemaMigrator(database, offMainThread).migrate()
        SqliteInviteCodeStorage.open(database, offMainThread).use { storage ->
            storage.savePlayer(StoredPlayer(inviterId, Instant.parse("2026-09-22T00:00:00Z")))
            InviteCodeLifecycleService(storage, InviteCodeGenerator { initial }, 1)
                .assign(inviterId, Instant.parse("2026-09-22T01:00:00Z"))
            InviteCodeLifecycleService(storage, InviteCodeGenerator { replacement }, 1)
                .rotate(inviterId, Instant.parse("2026-09-22T02:00:00Z"))
        }

        SqliteInviteCodeStorage.open(database, offMainThread).use { reopened ->
            assertEquals(replacement, reopened.activeInviteCode(inviterId)!!.code)
            assertEquals(true, reopened.isInviteCodeReserved(initial))
            assertEquals(true, reopened.isInviteCodeReserved(replacement))
        }
    }

    @Test
    fun `retained matching network hashes deny Claim and expired hashes are purged`() {
        val database = temporaryDirectory.resolve("network-hashes.db")
        val guard = BlockingOperationGuard { }
        val inviterId = UUID.fromString("00000000-0000-0000-0000-000000000005")
        val inviteeId = UUID.fromString("00000000-0000-0000-0000-000000000006")
        val invitationId = UUID.fromString("10000000-0000-0000-0000-000000000006")
        val observedAt = Instant.parse("2026-09-22T00:00:00Z")
        val confirmedAt = observedAt.plusSeconds(60)
        val expiresAt = observedAt.plus(Duration.ofDays(30))
        val code = InviteCode.parse("A25981", InviteCodeFormats.colorHex)
        val hash = "a".repeat(64)
        val keyId = "b".repeat(64)
        SqliteSchemaMigrator(database, guard).migrate()

        SqliteInviteCodeStorage.open(database, guard).use { storage ->
            storage.savePlayer(StoredPlayer(inviterId, observedAt, "Inviter"))
            storage.savePlayer(StoredPlayer(inviteeId, observedAt, "Invitee"))
            InviteCodeLifecycleService(storage, InviteCodeGenerator { code }, 1).assign(inviterId, observedAt)
            storage.recordNetworkHash(
                PlayerNetworkHash(inviterId, "c".repeat(64), "d".repeat(64), observedAt, expiresAt),
            )
            assertEquals(1, storage.purgeNetworkHashesWithDifferentKey(keyId))
            storage.recordNetworkHash(PlayerNetworkHash(inviterId, keyId, hash, observedAt, expiresAt))
            storage.recordNetworkHash(PlayerNetworkHash(inviteeId, keyId, hash, observedAt, expiresAt))
            val confirmation = ClaimConfirmation.present(
                inviteeId,
                inviterId,
                "Inviter",
                code,
                observedAt,
                Duration.ofMinutes(2),
            ).confirm(inviteeId, confirmedAt)

            val result = InvitationClaimService(
                storage,
                ClaimEligibilityPolicy(Duration.ofHours(24)),
                { invitationId },
                MatchingNetworkAction.DENY,
            ).claim(confirmation)

            assertEquals(true, result is InvitationClaimResult.MatchingNetworkDenied)
            assertEquals(emptyList<Invitation>(), storage.invitationsByInvitee(inviteeId))
            assertEquals(2, storage.purgeExpiredNetworkHashes(expiresAt))
            val stillMatches = storage.atomically(setOf(inviterId, inviteeId)) {
                it.hasMatchingNetworkHash(inviterId, inviteeId, expiresAt)
            }
            assertEquals(false, stillMatches)
        }
    }

    @Test
    fun `audited code rotation rolls back when the audit record cannot be saved`() {
        val database = temporaryDirectory.resolve("audited-rotation-rollback.db")
        val offMainThread = BlockingOperationGuard { }
        val inviterId = UUID.fromString("00000000-0000-0000-0000-000000000004")
        val initial = InviteCode.parse("A25981", InviteCodeFormats.colorHex)
        val replacement = InviteCode.parse("0B35E7", InviteCodeFormats.colorHex)
        val rotatedAt = Instant.parse("2026-09-22T02:00:00Z")
        val auditId = UUID.fromString("40000000-0000-0000-0000-000000000004")
        SqliteSchemaMigrator(database, offMainThread).migrate()
        SqliteInviteCodeStorage.open(database, offMainThread).use { storage ->
            storage.savePlayer(StoredPlayer(inviterId, Instant.parse("2026-09-22T00:00:00Z")))
            InviteCodeLifecycleService(storage, InviteCodeGenerator { initial }, 1)
                .assign(inviterId, Instant.parse("2026-09-22T01:00:00Z"))
            storage.saveAuditRecord(
                AuditRecord(
                    auditId,
                    InvitationAuditAction.CODE_ROTATED,
                    "operator",
                    "existing record",
                    rotatedAt,
                    playerId = inviterId,
                ),
            )

            assertThrows<SqliteStorageException> {
                InviteCodeLifecycleService(storage, InviteCodeGenerator { replacement }, 1).rotate(
                    inviterId,
                    rotatedAt,
                    AuditRecord(
                        auditId,
                        InvitationAuditAction.CODE_ROTATED,
                        "operator",
                        "rotate code",
                        rotatedAt,
                        playerId = inviterId,
                    ),
                )
            }

            assertEquals(initial, storage.activeInviteCode(inviterId)!!.code)
            assertEquals(false, storage.isInviteCodeReserved(replacement))
        }
    }

    @Test
    fun `concurrent claims persist exactly one invitation for an invitee`() {
        val database = temporaryDirectory.resolve("claims.db")
        val offMainThread = BlockingOperationGuard { }
        val firstInviter = UUID.fromString("00000000-0000-0000-0000-000000000011")
        val secondInviter = UUID.fromString("00000000-0000-0000-0000-000000000012")
        val invitee = UUID.fromString("00000000-0000-0000-0000-000000000013")
        val firstSeenAt = Instant.parse("2026-09-22T00:00:00Z")
        val idSequence = AtomicInteger()
        SqliteSchemaMigrator(database, offMainThread).migrate()
        SqliteInviteCodeStorage.open(database, offMainThread).use { storage ->
            listOf(firstInviter, secondInviter, invitee).forEach { playerId ->
                storage.savePlayer(StoredPlayer(playerId, firstSeenAt))
            }
            val inviteCodes = mapOf(
                firstInviter to InviteCode.parse("A25981", InviteCodeFormats.colorHex),
                secondInviter to InviteCode.parse("0B35E7", InviteCodeFormats.colorHex),
            )
            inviteCodes.forEach { (inviterId, inviteCode) ->
                InviteCodeLifecycleService(storage, InviteCodeGenerator { inviteCode }, 1)
                    .assign(inviterId, firstSeenAt)
            }
            val service = InvitationClaimService(
                transactions = storage,
                eligibilityPolicy = ClaimEligibilityPolicy(Duration.ofHours(24)),
                invitationIdGenerator = {
                    UUID(0x1000000000000000L, idSequence.incrementAndGet().toLong())
                },
            )
            val start = CountDownLatch(1)
            val executor = Executors.newFixedThreadPool(2)
            try {
                val attempts = listOf(firstInviter, secondInviter).map { inviterId ->
                    executor.submit<InvitationClaimResult> {
                        start.await()
                        service.claim(
                            ClaimConfirmation.present(
                                inviteeId = invitee,
                                inviterId = inviterId,
                                inviterName = "Inviter",
                                inviteCode = inviteCodes.getValue(inviterId),
                                presentedAt = firstSeenAt.plusSeconds(30),
                                validity = Duration.ofSeconds(30),
                            ).confirm(invitee, firstSeenAt.plusSeconds(60)),
                        )
                    }
                }
                start.countDown()
                val results = attempts.map { it.get(10, TimeUnit.SECONDS) }

                assertEquals(1, results.count { it is InvitationClaimResult.Claimed })
                assertEquals(1, results.count { it is InvitationClaimResult.Rejected })
                val persistedId = results.filterIsInstance<InvitationClaimResult.Claimed>().single().invitation.id
                assertEquals(persistedId, storage.invitation(persistedId)!!.id)
            } finally {
                executor.shutdownNow()
            }
        }
    }

    @Test
    fun `database constraint rejects a second invitation for one invitee`() {
        val database = temporaryDirectory.resolve("unique-invitee.db")
        val offMainThread = BlockingOperationGuard { }
        val firstInviter = UUID.fromString("00000000-0000-0000-0000-000000000031")
        val secondInviter = UUID.fromString("00000000-0000-0000-0000-000000000032")
        val invitee = UUID.fromString("00000000-0000-0000-0000-000000000033")
        val first = Invitation(
            UUID.fromString("10000000-0000-0000-0000-000000000031"),
            firstInviter,
            invitee,
            InvitationStatus.CLAIMED,
            Instant.parse("2026-09-22T01:00:00Z"),
        )
        val second = Invitation(
            UUID.fromString("10000000-0000-0000-0000-000000000032"),
            secondInviter,
            invitee,
            InvitationStatus.CLAIMED,
            Instant.parse("2026-09-22T02:00:00Z"),
        )
        SqliteSchemaMigrator(database, offMainThread).migrate()
        SqliteInviteCodeStorage.open(database, offMainThread).use { storage ->
            listOf(firstInviter, secondInviter, invitee).forEach {
                storage.savePlayer(StoredPlayer(it, Instant.EPOCH))
            }
            storage.saveInvitation(first)

            val error = assertThrows<SqliteStorageException> { storage.saveInvitation(second) }

            assertEquals(true, error.message!!.contains("operation was rejected"))
            assertEquals(first, storage.invitation(first.id))
            assertEquals(null, storage.invitation(second.id))
        }
    }

    @Test
    fun `qualification reward and audit records survive reopen`() {
        val database = temporaryDirectory.resolve("lifecycle-records.db")
        val offMainThread = BlockingOperationGuard { }
        val inviterId = UUID.fromString("00000000-0000-0000-0000-000000000021")
        val inviteeId = UUID.fromString("00000000-0000-0000-0000-000000000022")
        val invitationId = UUID.fromString("10000000-0000-0000-0000-000000000021")
        val qualifiedAt = Instant.parse("2026-09-22T04:00:00Z")
        val invitation = Invitation(
            id = invitationId,
            inviterId = inviterId,
            inviteeId = inviteeId,
            status = InvitationStatus.QUALIFIED,
            claimedAt = Instant.parse("2026-09-22T01:00:00Z"),
            qualifiedAt = qualifiedAt,
            qualificationPolicyId = "default",
            qualificationRevision = "sha256:qualification-v1",
        )
        val claimedInvitation = invitation.copy(
            status = InvitationStatus.CLAIMED,
            qualifiedAt = null,
            qualificationPolicyId = null,
            qualificationRevision = null,
        )
        val fact = QualificationFact(
            id = UUID.fromString("20000000-0000-0000-0000-000000000021"),
            invitationId = invitationId,
            policyId = "default",
            qualificationRevision = "sha256:qualification-v1",
            conditionId = "play-time",
            outcome = QualificationFactOutcome.SATISFIED,
            recordedAt = qualifiedAt,
        )
        val action = StoredRewardAction(
            id = UUID.fromString("30000000-0000-0000-0000-000000000021"),
            rewardDeliveryId = UUID.fromString("31000000-0000-0000-0000-000000000021"),
            invitationId = invitationId,
            recipientId = inviterId,
            position = 0,
            type = "message",
            payload = "Thanks for inviting a player",
            status = RewardActionStatus.PENDING,
            idempotencyKey = "qualification:$invitationId:inviter:0",
            createdAt = qualifiedAt,
            updatedAt = qualifiedAt,
        )
        val delivery = StoredRewardDelivery(
            id = action.rewardDeliveryId,
            invitationId = invitationId,
            rewardId = "qualification-default",
            status = RewardDeliveryStatus.PENDING,
            idempotencyKey = "qualification:$invitationId",
            createdAt = qualifiedAt,
            updatedAt = qualifiedAt,
        )
        val audit = AuditRecord(
            id = UUID.fromString("40000000-0000-0000-0000-000000000021"),
            action = InvitationAuditAction.FORCE_QUALIFIED,
            actor = "console",
            reason = "Manual acceptance",
            occurredAt = qualifiedAt,
            invitationId = invitationId,
            details = InvitationAuditDetails.ForceQualification("default", "sha256:qualification-v1"),
        )
        SqliteSchemaMigrator(database, offMainThread).migrate()
        SqliteInviteCodeStorage.open(database, offMainThread).use { storage ->
            storage.savePlayer(StoredPlayer(inviterId, Instant.EPOCH, "Inviter"))
            storage.savePlayer(StoredPlayer(inviteeId, Instant.EPOCH, "Invitee"))
            assertThrows<IllegalArgumentException> { storage.saveInvitation(invitation) }
            storage.saveInvitation(claimedInvitation)
            storage.saveQualifiedInvitation(invitation, listOf(fact))
            storage.saveRewardDelivery(delivery, listOf(action))
            storage.saveAuditRecord(audit)
        }

        SqliteInviteCodeStorage.open(database, offMainThread).use { reopened ->
            assertEquals(invitation, reopened.invitation(invitationId))
            assertEquals(fact, reopened.qualificationFact(fact.id))
            assertEquals(delivery, reopened.rewardDelivery(delivery.id))
            assertEquals(action, reopened.rewardAction(action.id))
            assertEquals(audit, reopened.auditRecord(audit.id))
        }
    }

    @Test
    fun `qualified Invitation count excludes claimed Invitations`() {
        val database = temporaryDirectory.resolve("qualified-invitation-count.db")
        val guard = BlockingOperationGuard { }
        val inviterId = UUID.fromString("00000000-0000-0000-0000-000000000071")
        val qualifiedInviteeId = UUID.fromString("00000000-0000-0000-0000-000000000072")
        val claimedInviteeId = UUID.fromString("00000000-0000-0000-0000-000000000073")
        val qualified = Invitation(
            UUID.fromString("10000000-0000-0000-0000-000000000071"),
            inviterId,
            qualifiedInviteeId,
            InvitationStatus.CLAIMED,
            Instant.EPOCH,
        ).qualify(Instant.EPOCH.plusSeconds(1), "default", "revision-1")
        val claimed = Invitation(
            UUID.fromString("10000000-0000-0000-0000-000000000072"),
            inviterId,
            claimedInviteeId,
            InvitationStatus.CLAIMED,
            Instant.EPOCH,
        )
        val fact = QualificationFact(
            UUID.fromString("20000000-0000-0000-0000-000000000071"),
            qualified.id,
            "default",
            "revision-1",
            "play-time",
            QualificationFactOutcome.SATISFIED,
            Instant.EPOCH.plusSeconds(1),
        )

        SqliteSchemaMigrator(database, guard).migrate()
        SqliteInviteCodeStorage.open(database, guard).use { storage ->
            listOf(inviterId, qualifiedInviteeId, claimedInviteeId).forEach {
                storage.savePlayer(StoredPlayer(it, Instant.EPOCH))
            }
            storage.saveInvitation(qualified.copy(
                status = InvitationStatus.CLAIMED,
                qualifiedAt = null,
                qualificationPolicyId = null,
                qualificationRevision = null,
            ))
            storage.saveInvitation(claimed)
            storage.saveQualifiedInvitation(qualified, listOf(fact))

            assertEquals(1, storage.qualifiedInvitationCount(inviterId))
        }
    }

    @Test
    fun `Reward Delivery and all actions roll back together`() {
        val database = temporaryDirectory.resolve("reward-rollback.db")
        val offMainThread = BlockingOperationGuard { }
        val recipientId = UUID.fromString("00000000-0000-0000-0000-000000000041")
        val delivery = StoredRewardDelivery(
            id = UUID.fromString("31000000-0000-0000-0000-000000000041"),
            invitationId = null,
            rewardId = "milestone-five",
            status = RewardDeliveryStatus.PENDING,
            idempotencyKey = "milestone:$recipientId:5",
            createdAt = Instant.EPOCH,
            updatedAt = Instant.EPOCH,
        )
        val first = StoredRewardAction(
            UUID.fromString("30000000-0000-0000-0000-000000000041"), delivery.id, null,
            recipientId, 0, "message", "First", RewardActionStatus.PENDING,
            "duplicate-action-key", Instant.EPOCH, Instant.EPOCH,
        )
        val second = first.copy(
            id = UUID.fromString("30000000-0000-0000-0000-000000000042"),
            position = 1,
        )
        SqliteSchemaMigrator(database, offMainThread).migrate()
        SqliteInviteCodeStorage.open(database, offMainThread).use { storage ->
            storage.savePlayer(StoredPlayer(recipientId, Instant.EPOCH))

            assertThrows<SqliteStorageException> {
                storage.saveRewardDelivery(delivery, listOf(first, second))
            }

            assertEquals(null, storage.rewardDelivery(delivery.id))
            assertEquals(null, storage.rewardAction(first.id))
        }
    }

    @Test
    fun `Invitation transition rolls back when its Audit Record cannot be saved`() {
        val database = temporaryDirectory.resolve("audit-rollback.db")
        val offMainThread = BlockingOperationGuard { }
        val inviterId = UUID.fromString("00000000-0000-0000-0000-000000000051")
        val inviteeId = UUID.fromString("00000000-0000-0000-0000-000000000052")
        val invitation = Invitation(
            UUID.fromString("10000000-0000-0000-0000-000000000051"),
            inviterId,
            inviteeId,
            InvitationStatus.CLAIMED,
            Instant.EPOCH,
        )
        val audit = AuditRecord(
            id = UUID.fromString("40000000-0000-0000-0000-000000000051"),
            action = InvitationAuditAction.FORCE_QUALIFIED,
            actor = "console",
            reason = "Test duplicate Audit Record",
            occurredAt = Instant.parse("2026-09-22T05:00:00Z"),
            invitationId = invitation.id,
            details = InvitationAuditDetails.ForceQualification("admin", "sha256:test"),
        )
        SqliteSchemaMigrator(database, offMainThread).migrate()
        SqliteInviteCodeStorage.open(database, offMainThread).use { storage ->
            storage.savePlayer(StoredPlayer(inviterId, Instant.EPOCH))
            storage.savePlayer(StoredPlayer(inviteeId, Instant.EPOCH))
            storage.saveInvitation(invitation)
            storage.saveAuditRecord(audit)
            val qualified = invitation.qualify(audit.occurredAt, "admin", "sha256:test")

            assertThrows<SqliteStorageException> {
                storage.saveAuditedInvitationTransition(
                    AuditedInvitationTransition(invitation, qualified, audit),
                )
            }

            assertEquals(invitation, storage.invitation(invitation.id))
        }
    }

    @Test
    fun `Eligibility Reset starts a new unique Claim generation and saves its Audit Record`() {
        val database = temporaryDirectory.resolve("eligibility-reset.db")
        val offMainThread = BlockingOperationGuard { }
        val oldInviter = UUID.fromString("00000000-0000-0000-0000-000000000061")
        val newInviter = UUID.fromString("00000000-0000-0000-0000-000000000062")
        val invitee = UUID.fromString("00000000-0000-0000-0000-000000000063")
        val initialFirstSeen = Instant.parse("2026-09-22T00:00:00Z")
        val resetAt = Instant.parse("2026-09-22T06:00:00Z")
        val oldInvitation = Invitation(
            UUID.fromString("10000000-0000-0000-0000-000000000061"),
            oldInviter,
            invitee,
            InvitationStatus.CLAIMED,
            Instant.parse("2026-09-22T01:00:00Z"),
        )
        val context = InvitationAdministrationContext(
            auditRecordId = UUID.fromString("40000000-0000-0000-0000-000000000061"),
            actor = "console",
            reason = "Restore eligibility after unlink",
            occurredAt = resetAt,
        )
        SqliteSchemaMigrator(database, offMainThread).migrate()
        SqliteInviteCodeStorage.open(database, offMainThread).use { storage ->
            listOf(oldInviter, newInviter, invitee).forEach {
                storage.savePlayer(StoredPlayer(it, initialFirstSeen))
            }
            storage.saveInvitation(oldInvitation)
            storage.saveAuditedInvitationTransition(
                oldInvitation.adminUnlink(
                    InvitationAdministrationContext(
                        UUID.fromString("40000000-0000-0000-0000-000000000060"),
                        "console",
                        "Unlink before restoring eligibility",
                        resetAt.minusSeconds(1),
                    ),
                ),
            )
            val reset = PlayerClaimState(invitee, initialFirstSeen, false, true)
                .adminResetEligibility(context)

            storage.saveAuditedClaimStateTransition(reset)
            InviteCodeLifecycleService(
                storage,
                InviteCodeGenerator { InviteCode.parse("A25981", InviteCodeFormats.colorHex) },
                1,
            ).assign(newInviter, resetAt)

            assertEquals(resetAt, storage.player(invitee)!!.firstSeenAt)
            assertEquals(reset.auditRecord, storage.auditRecord(context.auditRecordId))
            val claim = InvitationClaimService(
                transactions = storage,
                eligibilityPolicy = ClaimEligibilityPolicy(Duration.ofHours(24)),
                invitationIdGenerator = {
                    UUID.fromString("10000000-0000-0000-0000-000000000062")
                },
            ).claim(
                ClaimConfirmation.present(
                    invitee, newInviter, "NewInviter", InviteCode.parse("A25981"),
                    resetAt, Duration.ofSeconds(30),
                ).confirm(invitee, resetAt.plusSeconds(1)),
            )
            assertEquals(true, claim is InvitationClaimResult.Claimed)
        }
    }

    @Test
    fun `Eligibility Reset rolls back when its Audit Record cannot be saved`() {
        val database = temporaryDirectory.resolve("eligibility-reset-rollback.db")
        val offMainThread = BlockingOperationGuard { }
        val playerId = UUID.fromString("00000000-0000-0000-0000-000000000071")
        val firstSeenAt = Instant.parse("2026-09-22T00:00:00Z")
        val context = InvitationAdministrationContext(
            auditRecordId = UUID.fromString("40000000-0000-0000-0000-000000000071"),
            actor = "console",
            reason = "Test duplicate Audit Record",
            occurredAt = Instant.parse("2026-09-22T07:00:00Z"),
        )
        val existingAudit = PlayerClaimState(playerId, firstSeenAt, false, false)
            .adminResetEligibility(context).auditRecord
        SqliteSchemaMigrator(database, offMainThread).migrate()
        SqliteInviteCodeStorage.open(database, offMainThread).use { storage ->
            storage.savePlayer(StoredPlayer(playerId, firstSeenAt))
            storage.saveAuditRecord(existingAudit)
            val reset = PlayerClaimState(playerId, firstSeenAt, false, false)
                .adminResetEligibility(context)

            assertThrows<SqliteStorageException> { storage.saveAuditedClaimStateTransition(reset) }

            assertEquals(firstSeenAt, storage.player(playerId)!!.firstSeenAt)
        }
    }

    @Test
    fun `stale Invitation transition cannot replace a newer permanent state`() {
        val database = temporaryDirectory.resolve("stale-invitation-transition.db")
        val guard = BlockingOperationGuard { }
        val inviterId = UUID.fromString("00000000-0000-0000-0000-000000000081")
        val replacementId = UUID.fromString("00000000-0000-0000-0000-000000000082")
        val inviteeId = UUID.fromString("00000000-0000-0000-0000-000000000083")
        val claimed = Invitation(
            UUID.fromString("10000000-0000-0000-0000-000000000081"),
            inviterId,
            inviteeId,
            InvitationStatus.CLAIMED,
            Instant.EPOCH,
        )
        val qualified = claimed.adminForceQualify(
            Instant.parse("2026-09-22T08:00:00Z"),
            "default",
            "policy@1",
            InvitationAdministrationContext(
                UUID.fromString("40000000-0000-0000-0000-000000000081"),
                "console",
                "qualified first",
                Instant.parse("2026-09-22T08:00:00Z"),
            ),
        )
        val staleTransfer = claimed.adminTransfer(
            replacementId,
            InvitationAdministrationContext(
                UUID.fromString("40000000-0000-0000-0000-000000000082"),
                "console",
                "stale transfer",
                Instant.parse("2026-09-22T08:01:00Z"),
            ),
        )
        SqliteSchemaMigrator(database, guard).migrate()
        SqliteInviteCodeStorage.open(database, guard).use { storage ->
            listOf(inviterId, replacementId, inviteeId).forEach {
                storage.savePlayer(StoredPlayer(it, Instant.EPOCH))
            }
            storage.saveInvitation(claimed)
            storage.saveAuditedInvitationTransition(qualified)

            assertThrows<SqliteStorageException> {
                storage.saveAuditedInvitationTransition(staleTransfer)
            }

            assertEquals(qualified.invitation, storage.invitation(claimed.id))
            assertEquals(null, storage.auditRecord(staleTransfer.auditRecord.id))
        }
    }

    @Test
    fun `pending Reward Actions can be recovered after reopen and transitions remain auditable`() {
        val database = temporaryDirectory.resolve("pending-reward-recovery.db")
        val guard = BlockingOperationGuard { }
        val recipientId = UUID.fromString("00000000-0000-0000-0000-000000000091")
        val delivery = StoredRewardDelivery(
            UUID.fromString("31000000-0000-0000-0000-000000000091"),
            null,
            "login-reward",
            RewardDeliveryStatus.PENDING,
            "login:$recipientId",
            Instant.EPOCH,
            Instant.EPOCH,
        )
        val action = StoredRewardAction(
            UUID.fromString("30000000-0000-0000-0000-000000000091"),
            delivery.id,
            null,
            recipientId,
            0,
            "player-command",
            "kit welcome",
            RewardActionStatus.PENDING,
            "login:$recipientId:0",
            Instant.EPOCH,
            Instant.EPOCH,
        )
        SqliteSchemaMigrator(database, guard).migrate()
        SqliteInviteCodeStorage.open(database, guard).use { storage ->
            storage.savePlayer(StoredPlayer(recipientId, Instant.EPOCH))
            storage.saveRewardDelivery(delivery, listOf(action))
        }

        SqliteInviteCodeStorage.open(database, guard).use { reopened ->
            assertEquals(listOf(action), reopened.pendingRewardActions(recipientId))
            assertEquals(listOf(action), reopened.rewardActions(delivery.id))

            val processingAt = Instant.parse("2026-09-22T09:00:00Z")
            val deliveredAt = processingAt.plusSeconds(1)
            reopened.saveRewardAction(
                action.copy(status = RewardActionStatus.PROCESSING, updatedAt = processingAt),
            )
            reopened.saveRewardAction(
                action.copy(status = RewardActionStatus.DELIVERED, updatedAt = deliveredAt),
            )
            reopened.saveRewardDelivery(
                delivery.copy(status = RewardDeliveryStatus.DELIVERED, updatedAt = deliveredAt),
                listOf(action.copy(status = RewardActionStatus.DELIVERED, updatedAt = deliveredAt)),
            )

            assertEquals(emptyList<StoredRewardAction>(), reopened.pendingRewardActions(recipientId))
            assertEquals(
                listOf(RewardActionStatus.PENDING, RewardActionStatus.PROCESSING, RewardActionStatus.DELIVERED),
                reopened.rewardActionTransitions(action.id).map { it.currentStatus },
            )
            assertEquals(
                listOf(
                    RewardDeliveryStatus.PENDING,
                    RewardDeliveryStatus.PROCESSING,
                    RewardDeliveryStatus.DELIVERED,
                ),
                reopened.rewardDeliveryTransitions(delivery.id).map { it.currentStatus },
            )
        }
    }

    @Test
    fun `interrupted Reward Action becomes uncertain and only audited administration can retry it`() {
        val database = temporaryDirectory.resolve("reward-recovery.db")
        val guard = BlockingOperationGuard { }
        val recipientId = UUID.fromString("00000000-0000-0000-0000-0000000000b1")
        val delivery = StoredRewardDelivery(
            UUID.fromString("31000000-0000-0000-0000-0000000000b1"), null, "recovery",
            RewardDeliveryStatus.PENDING, "recovery-delivery", Instant.EPOCH, Instant.EPOCH,
        )
        val pending = StoredRewardAction(
            UUID.fromString("30000000-0000-0000-0000-0000000000b1"), delivery.id, null,
            recipientId, 0, "player-command", "kit retry", RewardActionStatus.PENDING,
            "recovery-action", Instant.EPOCH, Instant.EPOCH,
        )
        val processingAt = Instant.parse("2026-09-22T10:00:00Z")
        val recoveredAt = processingAt.plusSeconds(1)
        val resolvedAt = recoveredAt.plusSeconds(1)
        SqliteSchemaMigrator(database, guard).migrate()
        SqliteInviteCodeStorage.open(database, guard).use { storage ->
            storage.savePlayer(StoredPlayer(recipientId, Instant.EPOCH))
            storage.saveRewardDelivery(delivery, listOf(pending))
            storage.saveRewardAction(pending.copy(status = RewardActionStatus.PROCESSING, updatedAt = processingAt))
            assertThrows<IllegalArgumentException> {
                storage.saveRewardAction(
                    pending.copy(
                        status = RewardActionStatus.PROCESSING,
                        updatedAt = processingAt.minusMillis(1),
                        lastError = "stale error",
                    ),
                )
            }
            assertEquals(processingAt, storage.rewardAction(pending.id)!!.updatedAt)

            assertEquals(1, storage.recoverInterruptedRewardActions(recoveredAt))
            val uncertain = storage.rewardAction(pending.id)!!
            assertEquals(RewardActionStatus.UNCERTAIN, uncertain.status)
            assertThrows<IllegalArgumentException> {
                storage.saveRewardAction(
                    uncertain.copy(status = RewardActionStatus.PENDING, updatedAt = resolvedAt),
                )
            }

            val retried = storage.resolveUncertainRewardAction(
                pending.id,
                UncertainRewardActionResolution.RETRY,
                RewardAdministrationContext("console", "verified no command ran", resolvedAt),
            )
            assertEquals(RewardActionStatus.PENDING, retried.status)
            val resolution = storage.rewardActionTransitions(pending.id).last()
            assertEquals("console", resolution.actor)
            assertEquals("verified no command ran", resolution.reason)

            val processingAgain = retried.copy(
                status = RewardActionStatus.PROCESSING,
                updatedAt = resolvedAt.plusSeconds(1),
            )
            storage.saveRewardAction(processingAgain)
            val delivered = processingAgain.copy(
                status = RewardActionStatus.DELIVERED,
                updatedAt = resolvedAt.plusSeconds(2),
            )
            storage.saveRewardAction(delivered)
            assertThrows<IllegalArgumentException> {
                storage.saveRewardAction(
                    delivered.copy(status = RewardActionStatus.PENDING, updatedAt = resolvedAt.plusSeconds(3)),
                )
            }
        }
    }

    @Test
    fun `Reward Action can return to pending when recipient disconnects before the effect`() {
        val database = temporaryDirectory.resolve("reward-deferred-after-processing.db")
        val guard = BlockingOperationGuard { }
        val recipientId = UUID.fromString("00000000-0000-0000-0000-0000000000b2")
        val delivery = StoredRewardDelivery(
            UUID.fromString("31000000-0000-0000-0000-0000000000b2"), null, "deferred",
            RewardDeliveryStatus.PENDING, "deferred-delivery", Instant.EPOCH, Instant.EPOCH,
        )
        val pending = StoredRewardAction(
            UUID.fromString("30000000-0000-0000-0000-0000000000b2"), delivery.id, null,
            recipientId, 0, "player-command", "kit starter", RewardActionStatus.PENDING,
            "deferred-action", Instant.EPOCH, Instant.EPOCH,
        )
        val processingAt = Instant.parse("2026-09-22T10:00:00Z")
        val deferredAt = processingAt.plusNanos(1)

        SqliteSchemaMigrator(database, guard).migrate()
        SqliteInviteCodeStorage.open(database, guard).use { storage ->
            storage.savePlayer(StoredPlayer(recipientId, Instant.EPOCH))
            storage.saveRewardDelivery(delivery, listOf(pending))
            storage.saveRewardAction(pending.copy(
                status = RewardActionStatus.PROCESSING,
                updatedAt = processingAt,
            ))
            storage.saveRewardAction(pending.copy(updatedAt = deferredAt))

            assertEquals(RewardActionStatus.PENDING, storage.rewardAction(pending.id)!!.status)
            assertEquals(RewardDeliveryStatus.PENDING, storage.rewardDelivery(delivery.id)!!.status)
            assertEquals(
                listOf(
                    RewardActionStatus.PENDING,
                    RewardActionStatus.PROCESSING,
                    RewardActionStatus.PENDING,
                ),
                storage.rewardActionTransitions(pending.id).map { it.currentStatus },
            )
        }
    }

    @Test
    fun `Reward Delivery rejects a completed state with pending Actions`() {
        val database = temporaryDirectory.resolve("reward-aggregate-state.db")
        val guard = BlockingOperationGuard { }
        val recipientId = UUID.fromString("00000000-0000-0000-0000-0000000000c1")
        val delivery = StoredRewardDelivery(
            UUID.fromString("31000000-0000-0000-0000-0000000000c1"), null, "invalid",
            RewardDeliveryStatus.DELIVERED, "invalid-delivery", Instant.EPOCH, Instant.EPOCH,
        )
        val pending = StoredRewardAction(
            UUID.fromString("30000000-0000-0000-0000-0000000000c1"), delivery.id, null,
            recipientId, 0, "message", "hello", RewardActionStatus.PENDING,
            "invalid-action", Instant.EPOCH, Instant.EPOCH,
        )
        SqliteSchemaMigrator(database, guard).migrate()
        SqliteInviteCodeStorage.open(database, guard).use { storage ->
            storage.savePlayer(StoredPlayer(recipientId, Instant.EPOCH))

            assertThrows<IllegalArgumentException> { storage.saveRewardDelivery(delivery, listOf(pending)) }
            assertThrows<IllegalArgumentException> {
                storage.saveRewardDelivery(
                    delivery,
                    listOf(pending.copy(status = RewardActionStatus.DELIVERED)),
                )
            }
            assertEquals(null, storage.rewardDelivery(delivery.id))
        }
    }

    @Test
    fun `Reward aggregate rejects appended duplicate and mismatched Invitation Actions`() {
        val database = temporaryDirectory.resolve("reward-aggregate-boundaries.db")
        val guard = BlockingOperationGuard { }
        val recipientId = UUID.fromString("00000000-0000-0000-0000-0000000000c2")
        val invitationId = UUID.fromString("10000000-0000-0000-0000-0000000000c2")
        val delivery = StoredRewardDelivery(
            UUID.fromString("31000000-0000-0000-0000-0000000000c2"), invitationId, "aggregate",
            RewardDeliveryStatus.PENDING, "aggregate-delivery", Instant.EPOCH, Instant.EPOCH,
        )
        val action = StoredRewardAction(
            UUID.fromString("30000000-0000-0000-0000-0000000000c2"), delivery.id, invitationId,
            recipientId, 0, "message", "hello", RewardActionStatus.PENDING,
            "aggregate-action", Instant.EPOCH, Instant.EPOCH,
        )
        val duplicateWithDifferentState = action.copy(
            status = RewardActionStatus.PROCESSING,
            updatedAt = Instant.EPOCH.plusSeconds(1),
        )

        SqliteSchemaMigrator(database, guard).migrate()
        SqliteInviteCodeStorage.open(database, guard).use { storage ->
            assertThrows<IllegalArgumentException> {
                storage.saveRewardDelivery(delivery, listOf(action, duplicateWithDifferentState))
            }
            assertThrows<IllegalArgumentException> {
                storage.saveRewardDelivery(delivery, listOf(action.copy(invitationId = UUID.randomUUID())))
            }
        }

        val milestoneDelivery = delivery.copy(invitationId = null)
        val milestoneAction = action.copy(invitationId = null)
        SqliteInviteCodeStorage.open(database, guard).use { storage ->
            storage.savePlayer(StoredPlayer(recipientId, Instant.EPOCH))
            storage.saveRewardDelivery(milestoneDelivery, listOf(milestoneAction))
            assertThrows<IllegalArgumentException> {
                storage.saveRewardAction(
                    milestoneAction.copy(
                        id = UUID.randomUUID(),
                        position = 1,
                        idempotencyKey = "appended-action",
                    ),
                )
            }
            assertEquals(listOf(milestoneAction), storage.rewardActions(milestoneDelivery.id))
        }
    }

    @Test
    fun `Qualification Fact is immutable but accepts an identical replay`() {
        val database = temporaryDirectory.resolve("immutable-qualification-fact.db")
        val guard = BlockingOperationGuard { }
        val inviterId = UUID.fromString("00000000-0000-0000-0000-0000000000d1")
        val inviteeId = UUID.fromString("00000000-0000-0000-0000-0000000000d2")
        val invitation = Invitation(
            UUID.fromString("10000000-0000-0000-0000-0000000000d1"), inviterId, inviteeId,
            InvitationStatus.CLAIMED, Instant.EPOCH,
        )
        val fact = QualificationFact(
            UUID.fromString("20000000-0000-0000-0000-0000000000d1"), invitation.id,
            "default", "revision-1", "play-time", QualificationFactOutcome.SATISFIED, Instant.EPOCH,
        )
        SqliteSchemaMigrator(database, guard).migrate()
        SqliteInviteCodeStorage.open(database, guard).use { storage ->
            storage.savePlayer(StoredPlayer(inviterId, Instant.EPOCH))
            storage.savePlayer(StoredPlayer(inviteeId, Instant.EPOCH))
            storage.saveInvitation(invitation)
            storage.saveQualificationFact(fact)
            storage.saveQualificationFact(fact)

            assertThrows<SqliteStorageException> {
                storage.saveQualificationFact(
                    fact.copy(outcome = QualificationFactOutcome.UNSATISFIED, recordedAt = Instant.EPOCH.plusSeconds(1)),
                )
            }
            assertEquals(fact, storage.qualificationFact(fact.id))
        }
    }

    @Test
    fun `Qualification Fact batch rolls back when any fact conflicts`() {
        val database = temporaryDirectory.resolve("qualification-fact-batch-rollback.db")
        val guard = BlockingOperationGuard { }
        val inviterId = UUID.fromString("00000000-0000-0000-0000-0000000000e1")
        val inviteeId = UUID.fromString("00000000-0000-0000-0000-0000000000e2")
        val invitation = Invitation(
            UUID.fromString("10000000-0000-0000-0000-0000000000e1"), inviterId, inviteeId,
            InvitationStatus.CLAIMED, Instant.EPOCH,
        )
        val existing = QualificationFact(
            UUID.fromString("20000000-0000-0000-0000-0000000000e1"), invitation.id,
            "default", "revision-1", "existing", QualificationFactOutcome.SATISFIED, Instant.EPOCH,
        )
        val firstInBatch = QualificationFact(
            UUID.fromString("20000000-0000-0000-0000-0000000000e2"), invitation.id,
            "default", "revision-1", "new", QualificationFactOutcome.SATISFIED, Instant.EPOCH,
        )
        SqliteSchemaMigrator(database, guard).migrate()
        SqliteInviteCodeStorage.open(database, guard).use { storage ->
            storage.savePlayer(StoredPlayer(inviterId, Instant.EPOCH))
            storage.savePlayer(StoredPlayer(inviteeId, Instant.EPOCH))
            storage.saveInvitation(invitation)
            storage.saveQualificationFact(existing)

            assertThrows<SqliteStorageException> {
                storage.saveQualificationFacts(
                    listOf(
                        firstInBatch,
                        existing.copy(outcome = QualificationFactOutcome.UNSATISFIED),
                    ),
                )
            }

            assertNull(storage.qualificationFact(firstInBatch.id))
            assertEquals(existing, storage.qualificationFact(existing.id))
        }
    }

    @Test
    fun `write rollback failure reports uncertain database state`() {
        val database = temporaryDirectory.resolve("write-rollback-failure.db")
        val delegate = connect(database)
        val connection = Proxy.newProxyInstance(
            Connection::class.java.classLoader,
            arrayOf(Connection::class.java),
        ) { _, method, arguments ->
            if (method.name == "createStatement") {
                val statement = method.invoke(delegate, *(arguments ?: emptyArray())) as Statement
                return@newProxyInstance Proxy.newProxyInstance(
                    Statement::class.java.classLoader,
                    arrayOf(Statement::class.java),
                ) statementProxy@{ _, statementMethod, statementArguments ->
                    if (
                        statementMethod.name == "execute" &&
                        statementArguments?.firstOrNull() == "ROLLBACK"
                    ) {
                        throw SQLException("simulated write rollback failure")
                    }
                    try {
                        statementMethod.invoke(statement, *(statementArguments ?: emptyArray()))
                    } catch (error: InvocationTargetException) {
                        throw error.targetException
                    }
                }
            }
            try {
                method.invoke(delegate, *(arguments ?: emptyArray()))
            } catch (error: InvocationTargetException) {
                throw error.targetException
            }
        } as Connection

        try {
            val error = assertThrows<SqliteStorageException> {
                executeImmediateWrite(connection, database) { active ->
                    active.createStatement().use { it.execute("CREATE TABLE partial_write(value TEXT)") }
                    throw SQLException("simulated write failure")
                }
            }
            assertEquals(true, error.message!!.contains("database state is uncertain"))
            assertEquals("simulated write rollback failure", error.suppressed.single().message)
        } finally {
            delegate.close()
        }
    }

    @Test
    fun `player lookup claim state and active Invite Code reverse lookup support workflows`() {
        val database = temporaryDirectory.resolve("workflow-player-lookups.db")
        val guard = BlockingOperationGuard { }
        val first = StoredPlayer(UUID.fromString("00000000-0000-0000-0000-000000000201"), Instant.EPOCH, "SameName")
        val second = StoredPlayer(UUID.fromString("00000000-0000-0000-0000-000000000202"), Instant.EPOCH, "samename")
        val initial = InviteCode.parse("A25981", InviteCodeFormats.colorHex)
        val replacement = InviteCode.parse("0B35E7", InviteCodeFormats.colorHex)
        SqliteSchemaMigrator(database, guard).migrate()

        SqliteInviteCodeStorage.open(database, guard).use { storage ->
            storage.savePlayer(first)
            storage.savePlayer(second)
            storage.savePlayer(first.copy(lastKnownName = null))
            assertEquals("SameName", storage.player(first.id)!!.lastKnownName)
            assertEquals(listOf(first, second), storage.playersByLastKnownName("SAMENAME"))
            assertEquals(PlayerClaimState(first.id, Instant.EPOCH, false, false), storage.claimState(first.id))

            val lifecycle = InviteCodeLifecycleService(storage, InviteCodeGenerator { initial }, 1)
            lifecycle.assign(first.id, Instant.EPOCH)
            InviteCodeLifecycleService(storage, InviteCodeGenerator { replacement }, 1)
                .rotate(first.id, Instant.EPOCH.plusSeconds(1))

            assertNull(storage.activeInviteCode(initial))
            assertEquals(first.id, storage.activeInviteCode(replacement)!!.inviterId)
            assertEquals(
                first.id,
                storage.atomically(setOf(first.id)) { it.activeInviter(replacement) },
            )
        }
    }

    @Test
    fun `Invitation queries cover every Invitee generation and current Inviter stats`() {
        val database = temporaryDirectory.resolve("workflow-invitation-queries.db")
        val guard = BlockingOperationGuard { }
        val inviter = UUID.fromString("00000000-0000-0000-0000-000000000211")
        val invitee = UUID.fromString("00000000-0000-0000-0000-000000000212")
        val first = Invitation(
            UUID.fromString("10000000-0000-0000-0000-000000000211"), inviter, invitee,
            InvitationStatus.CLAIMED, Instant.EPOCH,
        )
        val second = Invitation(
            UUID.fromString("10000000-0000-0000-0000-000000000212"), inviter, invitee,
            InvitationStatus.CLAIMED, Instant.EPOCH.plusSeconds(2),
        )
        val fact = QualificationFact(
            UUID.fromString("20000000-0000-0000-0000-000000000211"), second.id,
            "default", "revision-1", "play-time", QualificationFactOutcome.SATISFIED,
            Instant.EPOCH.plusSeconds(3),
        )
        SqliteSchemaMigrator(database, guard).migrate()

        SqliteInviteCodeStorage.open(database, guard).use { storage ->
            storage.savePlayer(StoredPlayer(inviter, Instant.EPOCH))
            storage.savePlayer(StoredPlayer(invitee, Instant.EPOCH))
            storage.saveInvitation(first)
            val unlink = first.adminUnlink(
                InvitationAdministrationContext(
                    UUID.fromString("40000000-0000-0000-0000-000000000210"),
                    "console", "unlink before a new generation", Instant.EPOCH.plusMillis(500),
                ),
            )
            storage.saveAuditedInvitationTransition(unlink)
            val unlinked = unlink.invitation
            storage.saveAuditedClaimStateTransition(
                storage.claimState(invitee).adminResetEligibility(
                    InvitationAdministrationContext(
                        UUID.fromString("40000000-0000-0000-0000-000000000211"),
                        "console", "new generation", Instant.EPOCH.plusSeconds(1),
                    ),
                ),
            )
            storage.saveInvitation(second)
            val qualified = second.qualify(Instant.EPOCH.plusSeconds(3), "default", "revision-1")
            storage.saveQualifiedInvitation(qualified, listOf(fact))

            assertEquals(listOf(qualified, unlinked), storage.invitationsByInvitee(invitee))
            assertEquals(listOf(qualified, unlinked), storage.invitationsByInviter(inviter))
            assertEquals(InviterInvitationStats(claimed = 0, qualified = 1), storage.inviterInvitationStats(inviter))
            assertEquals(listOf(fact), storage.qualificationFacts(second.id))
        }
    }

    @Test
    fun `Audit history validates limits and has deterministic newest-first ordering`() {
        val database = temporaryDirectory.resolve("workflow-audit-history.db")
        val guard = BlockingOperationGuard { }
        val inviter = UUID.fromString("00000000-0000-0000-0000-000000000221")
        val invitee = UUID.fromString("00000000-0000-0000-0000-000000000222")
        val invitation = Invitation(
            UUID.fromString("10000000-0000-0000-0000-000000000221"), inviter, invitee,
            InvitationStatus.CLAIMED, Instant.EPOCH,
        )
        val older = AuditRecord(
            UUID.fromString("40000000-0000-0000-0000-000000000221"), InvitationAuditAction.UNLINKED,
            "console", "older", Instant.EPOCH.plusSeconds(1), invitationId = invitation.id,
        )
        val sameTimeLowerId = older.copy(
            id = UUID.fromString("40000000-0000-0000-0000-000000000222"), reason = "lower",
            occurredAt = Instant.EPOCH.plusSeconds(2),
        )
        val sameTimeHigherId = sameTimeLowerId.copy(
            id = UUID.fromString("40000000-0000-0000-0000-000000000223"), reason = "higher",
        )
        val playerRecord = AuditRecord(
            UUID.fromString("40000000-0000-0000-0000-000000000224"), InvitationAuditAction.ELIGIBILITY_RESET,
            "console", "player", Instant.EPOCH.plusSeconds(3), playerId = invitee,
        )
        SqliteSchemaMigrator(database, guard).migrate()

        SqliteInviteCodeStorage.open(database, guard).use { storage ->
            storage.savePlayer(StoredPlayer(inviter, Instant.EPOCH))
            storage.savePlayer(StoredPlayer(invitee, Instant.EPOCH))
            storage.saveInvitation(invitation)
            listOf(older, sameTimeLowerId, sameTimeHigherId, playerRecord).forEach(storage::saveAuditRecord)

            assertEquals(listOf(sameTimeHigherId, sameTimeLowerId), storage.auditHistoryByInvitation(invitation.id, 2))
            assertEquals(listOf(playerRecord), storage.auditHistoryByPlayer(invitee, 10))
            assertThrows<IllegalArgumentException> { storage.auditHistoryByInvitation(invitation.id, 0) }
            assertThrows<IllegalArgumentException> { storage.auditHistoryByPlayer(invitee, 101) }
        }
    }

    @Test
    fun `Reward queries expose Invitation deliveries and global Action backlog counts`() {
        val database = temporaryDirectory.resolve("workflow-reward-queries.db")
        val guard = BlockingOperationGuard { }
        val inviter = UUID.fromString("00000000-0000-0000-0000-000000000231")
        val invitee = UUID.fromString("00000000-0000-0000-0000-000000000232")
        val invitation = Invitation(
            UUID.fromString("10000000-0000-0000-0000-000000000231"), inviter, invitee,
            InvitationStatus.CLAIMED, Instant.EPOCH,
        )
        SqliteSchemaMigrator(database, guard).migrate()

        SqliteInviteCodeStorage.open(database, guard).use { storage ->
            storage.savePlayer(StoredPlayer(inviter, Instant.EPOCH))
            storage.savePlayer(StoredPlayer(invitee, Instant.EPOCH))
            storage.saveInvitation(invitation)
            val aggregates = (1..3).map { offset ->
                val delivery = StoredRewardDelivery(
                    UUID(0x3100000000000000L, offset.toLong()), invitation.id, "reward-$offset",
                    RewardDeliveryStatus.PENDING, "delivery-$offset", Instant.EPOCH.plusSeconds(offset.toLong()),
                    Instant.EPOCH.plusSeconds(offset.toLong()),
                )
                val action = StoredRewardAction(
                    UUID(0x3000000000000000L, offset.toLong()), delivery.id, invitation.id, inviter, 0,
                    "message", "reward-$offset", RewardActionStatus.PENDING, "action-$offset",
                    delivery.createdAt, delivery.updatedAt,
                )
                storage.saveRewardDelivery(delivery, listOf(action))
                delivery to action
            }
            val processingAt = Instant.EPOCH.plusSeconds(10)
            storage.saveRewardAction(aggregates[0].second.copy(status = RewardActionStatus.PROCESSING, updatedAt = processingAt))
            storage.recoverInterruptedRewardActions(processingAt.plusSeconds(1))
            storage.saveRewardAction(aggregates[1].second.copy(status = RewardActionStatus.PROCESSING, updatedAt = processingAt.plusSeconds(2)))

            assertEquals(
                aggregates.map { it.first.id }.reversed(),
                storage.rewardDeliveries(invitation.id).map { it.id },
            )
            assertEquals(RewardBacklogCounts(pending = 1, processing = 1, uncertain = 1), storage.rewardBacklogCounts())
        }
    }

    @Test
    fun `version five migrates through workflow schemas without making player names unique`() {
        val database = temporaryDirectory.resolve("workflow-v5-to-v6.db")
        val guard = BlockingOperationGuard { }
        SqliteSchemaMigrator(database, guard, SqliteSchemaMigrator.DEFAULT_MIGRATIONS.take(5)).migrate()

        assertEquals(SqliteSchemaMigrator.currentVersion, SqliteSchemaMigrator(database, guard).migrate())
        connect(database).use { connection ->
            val indexes = connection.prepareStatement(
                "SELECT name FROM sqlite_master WHERE type = 'index' AND name LIKE 'invitecode_query_%' ORDER BY name",
            ).use { statement ->
                statement.executeQuery().use { result ->
                    buildList { while (result.next()) add(result.getString(1)) }
                }
            }
            assertEquals(
                listOf(
                    "invitecode_query_audit_by_invitation",
                    "invitecode_query_audit_by_player",
                    "invitecode_query_codes_active_reverse",
                    "invitecode_query_invitations_by_invitee",
                    "invitecode_query_invitations_by_inviter",
                    "invitecode_query_players_by_name",
                    "invitecode_query_qualification_facts",
                    "invitecode_query_reward_actions_by_status",
                    "invitecode_query_reward_deliveries_by_invitation",
                ),
                indexes,
            )
        }
        SqliteInviteCodeStorage.open(database, guard).use { storage ->
            val first = StoredPlayer(UUID.fromString("00000000-0000-0000-0000-000000000241"), Instant.EPOCH, "Duplicate")
            val second = StoredPlayer(UUID.fromString("00000000-0000-0000-0000-000000000242"), Instant.EPOCH, "duplicate")
            storage.savePlayer(first)
            storage.savePlayer(second)
            assertEquals(listOf(first, second), storage.playersByLastKnownName("DUPLICATE"))
        }
    }
}
