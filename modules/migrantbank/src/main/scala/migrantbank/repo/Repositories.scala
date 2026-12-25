package migrantbank.repo

import java.time.Instant
import java.util.UUID

import com.augustnagro.magnum.*
import migrantbank.domain.*
import migrantbank.security.TokenHash

case class UserRow(
    id: UUID,
    phone: String,
    firstName: String,
    lastName: String,
    dateOfBirth: String,
    address: String,
    ssnEnc: String,
    ssnLast4: String,
    kycStatus: KycStatus,
    passwordHash: Option[String],
    role: String,
    createdAt: Instant
) derives DbCodec

case class AccountRow(
    id: UUID,
    userId: Option[UUID],
    accountType: String,
    name: String,
    currency: String,
    balanceMinor: Long,
    createdAt: Instant
) derives DbCodec

/**
  * For an `UPDATE` or `DELETE` by key. Throwing rolls the transaction back.
  */
private def expectOneRow(changed: Int, missing: => AppError): Unit =
  changed match {
    case 1 => ()
    case 0 => throw missing
    case n => throw new IllegalStateException(s"Expected to change one row, changed $n")
  }

/**
  * The ids as the text of a PostgreSQL array, for `ANY($ids::uuid[])`.
  */
private def uuidArray(ids: Iterable[UUID]): String =
  ids.mkString("{", ",", "}")

private val MaxRows = 500

private def rowLimit(requested: Int): Int =
  requested.max(1).min(MaxRows)

object UserRepo {

  // In the order of the fields of UserRow: Magnum reads by position.
  private val columns = SqlLiteral(
    "id, phone, first_name, last_name, date_of_birth, address, ssn_enc, ssn_last4, kyc_status, " +
      "password_hash, role, created_at"
  )

  def insert(
      id: UUID,
      profile: UserProfile,
      ssnEnc: String,
      ssnLast4: String,
      kyc: KycStatus
  )(using DbTx): Unit =
    expectOneRow(
      sql"""INSERT INTO users (id, phone, first_name, last_name, date_of_birth, address, ssn_enc, ssn_last4, kyc_status)
            VALUES ($id, ${profile.phone}, ${profile.firstName}, ${profile.lastName}, ${profile.dateOfBirth}, ${profile.address}, $ssnEnc, $ssnLast4, $kyc)""".update
        .run(),
      AppError.Internal("User not stored")
    )

  def findByPhone(phone: String)(using DbCon): Option[UserRow] =
    sql"SELECT $columns FROM users WHERE phone = $phone"
      .query[UserRow]
      .run()
      .headOption

  def findById(id: UUID)(using DbCon): Option[UserRow] =
    sql"SELECT $columns FROM users WHERE id = $id"
      .query[UserRow]
      .run()
      .headOption

  def get(id: UUID)(using DbCon): UserRow =
    findById(id).getOrElse(
      throw new RuntimeException(s"User $id not found")
    )

  def updateKyc(id: UUID, status: KycStatus)(using DbTx): Unit =
    expectOneRow(
      sql"UPDATE users SET kyc_status = $status WHERE id = $id".update.run(),
      AppError.NotFound(s"User $id not found")
    )

  def updatePassword(id: UUID, hash: String)(using DbTx): Unit =
    expectOneRow(
      sql"UPDATE users SET password_hash = $hash WHERE id = $id".update.run(),
      AppError.NotFound(s"User $id not found")
    )

  def listPendingKyc()(using DbCon): List[UserRow] =
    sql"SELECT $columns FROM users WHERE kyc_status IN ('PENDING','MANUAL_REVIEW_REQUIRED') ORDER BY created_at DESC LIMIT 200"
      .query[UserRow]
      .run()
      .toList

}

object SmsCodeRepo {

  def upsert(userId: UUID, code: String, expiresAt: Instant)(using
      DbCon
  ): Unit =
    sql"""
      INSERT INTO sms_codes (user_id, code_hash, expires_at) VALUES ($userId, ${TokenHash
        .sha256Hex(code)}, $expiresAt)
      ON CONFLICT (user_id) DO UPDATE SET code_hash = EXCLUDED.code_hash, expires_at = EXCLUDED.expires_at, created_at = now()
    """.update.run(): Unit

  def verify(userId: UUID, code: String, now: Instant)(using DbCon): Boolean =
    sql"SELECT code_hash, expires_at FROM sms_codes WHERE user_id = $userId"
      .query[(String, Instant)]
      .run()
      .headOption
      .exists { (hash, exp) =>
        exp.isAfter(now) && hash == TokenHash.sha256Hex(code)
      }

  /**
    * Uses the code up. False when it is wrong, expired or already used, also when several requests
    * send it at once.
    */
  def consume(userId: UUID, code: String, now: Instant)(using DbTx): Boolean =
    sql"""DELETE FROM sms_codes
          WHERE user_id = $userId AND code_hash = ${TokenHash.sha256Hex(
        code
      )} AND expires_at > $now""".update
      .run() == 1

}

object AccountRepo {

  private val columns = SqlLiteral(
    "id, user_id, account_type, name, currency, balance_minor, created_at"
  )

  /**
    * Locks the main accounts of `owners` and the given system accounts until the transaction ends.
    *
    * Always in id order, so that two transfers between the same accounts can't deadlock. NO KEY,
    * because a plain FOR UPDATE would also block inserts of ledger entries that refer to the
    * account.
    */
  def lock(owners: Set[UUID], systemAccounts: Set[UUID] = Set.empty)(using
      DbTx
  ): List[AccountRow] =
    sql"""SELECT $columns FROM accounts
          WHERE (account_type = 'USER' AND user_id = ANY(${uuidArray(owners)}::uuid[]))
             OR id = ANY(${uuidArray(systemAccounts)}::uuid[])
          ORDER BY id
          FOR NO KEY UPDATE"""
      .query[AccountRow]
      .run()
      .toList

  /**
    * Takes the amount if the balance covers it; false (and no change) if it doesn't.
    */
  def debit(id: UUID, amountMinor: Long)(using DbTx): Boolean =
    sql"""UPDATE accounts SET balance_minor = balance_minor - $amountMinor
          WHERE id = $id AND balance_minor >= $amountMinor""".update.run() == 1

  /**
    * For clearing accounts, whose balance may go below zero.
    */
  def debitClearing(id: UUID, amountMinor: Long)(using DbTx): Unit =
    expectOneRow(
      sql"""UPDATE accounts SET balance_minor = balance_minor - $amountMinor
            WHERE id = $id AND account_type = 'SYSTEM'""".update.run(),
      AppError.NotFound("System account not found")
    )

  def credit(id: UUID, amountMinor: Long)(using DbTx): Unit =
    expectOneRow(
      sql"UPDATE accounts SET balance_minor = balance_minor + $amountMinor WHERE id = $id".update
        .run(),
      AppError.NotFound("Account not found")
    )

  /**
    * Get-or-create the user's main account, in one statement: two concurrent callers get the same
    * account.
    */
  def ensureUserAccount(userId: UUID, currency: String)(using
      DbTx
  ): AccountRow =
    sql"""INSERT INTO accounts (id, user_id, account_type, name, currency, balance_minor)
          VALUES (${UUID.randomUUID()}, $userId, 'USER', 'USER_MAIN', $currency, 0)
          ON CONFLICT (user_id) WHERE account_type = 'USER'
          DO SELECT
          RETURNING $columns"""
      .query[AccountRow]
      .run()
      .head

  def getUserAccount(userId: UUID)(using DbCon): Option[AccountRow] =
    sql"SELECT $columns FROM accounts WHERE user_id = $userId AND account_type = 'USER'"
      .query[AccountRow]
      .run()
      .headOption

}

object TransferRepo {

  // In the order of the fields of Transfer: Magnum reads by position.
  private val columns = SqlLiteral(
    "id, transfer_type, from_user_id, to_user_id, ach_destination, amount_minor, currency, note, " +
      "status, idempotency_key, risk_flag, risk_reason, created_at"
  )

  def insert(t: Transfer)(using DbTx): Unit =
    expectOneRow(
      sql"""
        INSERT INTO transfers ($columns)
        VALUES (${t.id}, ${t.transferType}, ${t.fromUserId}, ${t.toUserId}, ${t.achDestination}, ${t.amount.amountMinor}, ${t.amount.currency}, ${t.note}, ${t.status}, ${t.idempotencyKey}, ${t.riskFlag}, ${t.riskReason}, ${t.createdAt})
      """.update.run(),
      AppError.Internal("Transfer not stored")
    )

  def sumOutgoingVolume(userId: UUID)(using DbCon): Long =
    sql"SELECT COALESCE(SUM(amount_minor), 0)::bigint FROM transfers WHERE from_user_id = $userId AND status IN ('PROCESSING','COMPLETED')"
      .query[Long]
      .run()
      .head

  /**
    * Call it with the sender's account locked: then a second request with the same key waits, and
    * finds the transfer of the first.
    */
  def findByIdempotency(
      fromUserId: UUID,
      transferType: TransferType,
      key: String
  )(using DbTx): Option[Transfer] =
    sql"""SELECT $columns FROM transfers
          WHERE from_user_id = $fromUserId AND transfer_type = $transferType AND idempotency_key = $key"""
      .query[Transfer]
      .run()
      .headOption

  /**
    * Transfers the user sent, newest first.
    */
  def listByUser(userId: UUID, limit: Int = 200)(using DbCon): List[Transfer] =
    sql"""SELECT $columns FROM transfers WHERE from_user_id = $userId
          ORDER BY created_at DESC LIMIT ${rowLimit(limit)}"""
      .query[Transfer]
      .run()
      .toList

  def findById(transferId: UUID)(using DbCon): Option[Transfer] =
    sql"SELECT $columns FROM transfers WHERE id = $transferId"
      .query[Transfer]
      .run()
      .headOption

  /**
    * Ends a transfer that is still PROCESSING. None when there is no such transfer or it had ended
    * before, so only one of several callers gets it.
    */
  def finish(transferId: UUID, status: TransferStatus)(using DbTx): Option[Transfer] =
    sql"""UPDATE transfers SET status = $status
          WHERE id = $transferId AND status = 'PROCESSING'
          RETURNING $columns"""
      .query[Transfer]
      .run()
      .headOption

  def listFlagged(limit: Int)(using DbCon): List[Transfer] =
    sql"SELECT $columns FROM transfers WHERE risk_flag ORDER BY created_at DESC LIMIT ${rowLimit(limit)}"
      .query[Transfer]
      .run()
      .toList

}

object RefreshTokenRepo {

  def insert(
      tokenId: UUID,
      userId: UUID,
      tokenHash: String,
      expiresAt: Instant
  )(using DbCon): Unit =
    sql"INSERT INTO refresh_tokens (token_id, user_id, token_hash, expires_at) VALUES ($tokenId, $userId, $tokenHash, $expiresAt)".update
      .run(): Unit

  /**
    * Uses the token up. False when it is unknown, expired or already used, so of several requests
    * with the same token only one gets true.
    */
  def consume(userId: UUID, tokenHash: String, now: Instant)(using DbTx): Boolean =
    sql"""UPDATE refresh_tokens SET revoked_at = $now
          WHERE user_id = $userId AND token_hash = $tokenHash
            AND revoked_at IS NULL AND expires_at > $now""".update.run() == 1

}

object AuditRepo {

  def append(
      kind: String,
      userId: Option[UUID],
      correlationId: String,
      details: String
  )(using DbCon): Unit =
    sql"INSERT INTO audit_events (kind, user_id, correlation_id, details) VALUES ($kind, $userId, $correlationId, $details)".update
      .run(): Unit

  def listLatest(limit: Int)(using DbCon): List[AuditEvent] =
    sql"""SELECT at, kind, user_id, correlation_id, details FROM audit_events
          ORDER BY id DESC LIMIT ${rowLimit(limit)}"""
      .query[AuditEvent]
      .run()
      .toList

}

object CardRepo {

  private val columns = SqlLiteral(
    "id, user_id, kind, last4, status, delivery_status, created_at"
  )

  def listByUser(userId: UUID)(using DbCon): List[Card] =
    sql"""SELECT $columns FROM cards WHERE user_id = $userId
          ORDER BY created_at DESC, id LIMIT $MaxRows"""
      .query[Card]
      .run()
      .toList

  def insert(card: Card)(using DbTx): Unit =
    expectOneRow(
      sql"""INSERT INTO cards ($columns)
            VALUES (${card.id}, ${card.userId}, ${card.kind}, ${card.last4}, ${card.status}, ${card.deliveryStatus}, ${card.createdAt})""".update
        .run(),
      AppError.Internal("Card not stored")
    )

  def updateDelivery(cardId: UUID, status: DeliveryStatus)(using DbTx): Unit =
    expectOneRow(
      sql"UPDATE cards SET delivery_status = $status WHERE id = $cardId".update.run(),
      AppError.NotFound(s"Card $cardId not found")
    )

}

object FamilyRepo {

  def create(group: FamilyGroup)(using DbTx): Unit = {
    expectOneRow(
      sql"""INSERT INTO family_groups (id, owner_user_id, created_at)
            VALUES (${group.id}, ${group.ownerUserId}, ${group.createdAt})""".update.run(),
      AppError.Internal("Family group not stored")
    )
    val _ = sql"""INSERT INTO family_members (group_id, user_id)
                  SELECT ${group.id}, unnest(${uuidArray(group.memberUserIds)}::uuid[])""".update
      .run()
  }

  // The LIMIT counts groups, so it is applied before the members are joined.
  def listByOwner(owner: UUID)(using DbCon): List[FamilyGroup] =
    toGroups(
      sql"""SELECT g.id, g.owner_user_id, g.created_at, m.user_id
            FROM (SELECT id, owner_user_id, created_at FROM family_groups
                  WHERE owner_user_id = $owner ORDER BY created_at DESC, id LIMIT $MaxRows) g
            LEFT JOIN family_members m ON m.group_id = g.id
            ORDER BY g.created_at DESC, g.id"""
        .query[(UUID, UUID, Instant, Option[UUID])]
        .run()
    )

  def get(groupId: UUID)(using DbCon): Option[FamilyGroup] =
    toGroups(
      sql"""SELECT g.id, g.owner_user_id, g.created_at, m.user_id
            FROM family_groups g LEFT JOIN family_members m ON m.group_id = g.id
            WHERE g.id = $groupId"""
        .query[(UUID, UUID, Instant, Option[UUID])]
        .run()
    ).headOption

  /**
    * One group per id, in the order of the rows.
    */
  private def toGroups(rows: Vector[(UUID, UUID, Instant, Option[UUID])]): List[FamilyGroup] = {
    val members = rows.groupMap((id, _, _, _) => id)((_, _, _, member) => member)
    rows
      .distinctBy((id, _, _, _) => id)
      .map((id, owner, createdAt, _) =>
        FamilyGroup(id, owner, members(id).flatten.toSet, createdAt)
      )
      .toList
  }

}

object LoanRepo {

  private val columns = SqlLiteral(
    "id, user_id, principal_minor, currency, fee_minor, due_date, status, created_at"
  )

  def insert(loan: Loan)(using DbTx): Unit =
    expectOneRow(
      sql"""INSERT INTO loans ($columns)
            VALUES (${loan.id}, ${loan.userId}, ${loan.principal.amountMinor}, ${loan.principal.currency}, ${loan.feeMinor}, ${loan.dueDateIso}::date, ${loan.status}, ${loan.createdAt})""".update
        .run(),
      AppError.Internal("Loan not stored")
    )

  def listByUser(userId: UUID)(using DbCon): List[Loan] =
    sql"""SELECT $columns FROM loans WHERE user_id = $userId
          ORDER BY created_at DESC, id LIMIT $MaxRows"""
      .query[Loan]
      .run()
      .toList

}

object LedgerRepo {

  /**
    * Moves money between two accounts locked with [[AccountRepo.lock]], and writes both sides to
    * the ledger. The entries of one movement add up to zero.
    *
    * @param overdraw
    *   Lets `from`, a clearing account, go below zero.
    */
  def move(
      from: AccountRow,
      to: AccountRow,
      amount: Money,
      entryType: LedgerEntryType,
      transferId: Option[UUID] = None,
      loanId: Option[UUID] = None,
      overdraw: Boolean = false,
      insufficient: String = "Insufficient funds"
  )(using DbTx): Unit = {
    if (from.currency != amount.currency || to.currency != amount.currency)
      throw AppError.Validation("Currency mismatch")

    if (overdraw) AccountRepo.debitClearing(from.id, amount.amountMinor)
    else if (!AccountRepo.debit(from.id, amount.amountMinor))
      throw AppError.Validation(insufficient)
    AccountRepo.credit(to.id, amount.amountMinor)

    val _ =
      sql"""INSERT INTO ledger_entries (id, account_id, transfer_id, loan_id, entry_type, amount_minor, currency)
            VALUES (uuidv7(), ${from.id}, $transferId, $loanId, $entryType, ${-amount.amountMinor}, ${amount.currency}),
                   (uuidv7(), ${to.id}, $transferId, $loanId, $entryType, ${amount.amountMinor}, ${amount.currency})""".update
        .run()
  }

}

// System accounts for clearing/settlement
object SystemAccounts {

  val TopupClearing: UUID =
    UUID.fromString("00000000-0000-0000-0000-000000000001")

  val CashClearing: UUID =
    UUID.fromString("00000000-0000-0000-0000-000000000002")

  val LoanFund: UUID = UUID.fromString("00000000-0000-0000-0000-000000000003")

  val AchClearing: UUID =
    UUID.fromString("00000000-0000-0000-0000-000000000004")

}

object PaycheckRepo {

  def upsert(e: PaycheckEnrollment)(using DbTx): Unit =
    expectOneRow(
      sql"""INSERT INTO paycheck_enrollments (user_id, employer_name, partner_ref, created_at)
            VALUES (${e.userId}, ${e.employerName}, ${e.partnerRef}, ${e.createdAt})
            ON CONFLICT (user_id) DO UPDATE
            SET employer_name = EXCLUDED.employer_name, partner_ref = EXCLUDED.partner_ref,
                created_at = EXCLUDED.created_at""".update.run(),
      AppError.Internal("Enrollment not stored")
    )

  def get(userId: UUID)(using DbCon): Option[PaycheckEnrollment] =
    sql"SELECT user_id, employer_name, partner_ref, created_at FROM paycheck_enrollments WHERE user_id = $userId"
      .query[PaycheckEnrollment]
      .run()
      .headOption

}

object TicketRepo {

  private val columns = SqlLiteral("id, user_id, message, status, created_at")

  def insert(t: SupportTicket)(using DbTx): Unit =
    expectOneRow(
      sql"""INSERT INTO support_tickets ($columns)
            VALUES (${t.id}, ${t.userId}, ${t.message}, ${t.status}, ${t.createdAt})""".update
        .run(),
      AppError.Internal("Ticket not stored")
    )

  def listByUser(userId: UUID)(using DbCon): List[SupportTicket] =
    sql"""SELECT $columns FROM support_tickets WHERE user_id = $userId
          ORDER BY created_at DESC LIMIT $MaxRows"""
      .query[SupportTicket]
      .run()
      .toList

}
