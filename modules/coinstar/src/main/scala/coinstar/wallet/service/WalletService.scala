package coinstar.wallet.service

import coinstar.wallet.domain.*
import coinstar.wallet.persistence.{inTransaction, LedgerRepo, VoucherRepo, WalletRepo}
import io.getquill.*
import io.getquill.jdbczio.Quill
import zio.*

trait WalletService {

  def listWallets(userId: UserId): IO[DomainError, List[Wallet]]
  def createWallet(userId: UserId, asset: Asset): IO[DomainError, Wallet]
  def getWallet(userId: UserId, walletId: WalletId): IO[DomainError, Wallet]

  def redeemVoucher(
      userId: UserId,
      walletId: WalletId,
      code: String
  ): IO[DomainError, LedgerTxId]

  def readiness: IO[DomainError, Unit]

}

object WalletService {

  def listWallets(
      userId: UserId
  ): ZIO[WalletService, DomainError, List[Wallet]] =
    ZIO.serviceWithZIO[WalletService](_.listWallets(userId))

  def createWallet(
      userId: UserId,
      asset: Asset
  ): ZIO[WalletService, DomainError, Wallet] =
    ZIO.serviceWithZIO[WalletService](_.createWallet(userId, asset))

  def getWallet(
      userId: UserId,
      walletId: WalletId
  ): ZIO[WalletService, DomainError, Wallet] =
    ZIO.serviceWithZIO[WalletService](_.getWallet(userId, walletId))

  def redeemVoucher(
      userId: UserId,
      walletId: WalletId,
      code: String
  ): ZIO[WalletService, DomainError, LedgerTxId] =
    ZIO.serviceWithZIO[WalletService](_.redeemVoucher(userId, walletId, code))

  def readiness: ZIO[WalletService, DomainError, Unit] =
    ZIO.serviceWithZIO[WalletService](_.readiness)

}

final class WalletServiceLive(
    quill: Quill.Postgres[SnakeCase],
    walletRepo: WalletRepo,
    ledgerRepo: LedgerRepo,
    voucherRepo: VoucherRepo
) extends WalletService {

  override def listWallets(userId: UserId): IO[DomainError, List[Wallet]] =
    walletRepo.listByUser(userId)

  override def createWallet(
      userId: UserId,
      asset: Asset
  ): IO[DomainError, Wallet] =
    walletRepo.createIfMissing(userId, asset)

  override def getWallet(
      userId: UserId,
      walletId: WalletId
  ): IO[DomainError, Wallet] =
    walletRepo.findById(userId, walletId)

  override def readiness: IO[DomainError, Unit] =
    walletRepo.ping

  /**
    * Voucher redeem = voucher status update + credit of a wallet + ledger tx recording, in one
    * transaction: all of it happens or none.
    *
    * In production you likely want:
    *   - risk checks / AML / velocity limits
    *   - auditing + immutable append-only ledger
    */
  override def redeemVoucher(
      userId: UserId,
      walletId: WalletId,
      code: String
  ): IO[DomainError, LedgerTxId] =
    quill.inTransaction {
      for {
        now     <- Clock.instant
        wallet  <- walletRepo.findById(userId, walletId)
        voucher <- voucherRepo
                     .find(code)
                     .someOrFail(DomainError.NotFound("Voucher not found"))
        _ <- ZIO
               .fail(DomainError.Validation("Voucher expired"))
               .when(voucher.expiresAt.isBefore(now))
        _ <- ZIO
               .fail(
                 DomainError.Validation("Voucher asset does not match wallet asset")
               )
               .when(voucher.asset != wallet.asset.code)

        // Of several requests with the same code, only one gets past this line.
        _ <- voucherRepo.markRedeemed(code, userId.value, now)

        txId <- ledgerRepo.createTx(userId, kind = "KIOSK_VOUCHER_REDEEM")
        _    <- ledgerRepo.addEntry(
               txId,
               walletId,
               wallet.asset.code,
               deltaMinor = voucher.amountMinor
             )
        _ <- walletRepo.credit(walletId, voucher.amountMinor)
      } yield txId
    }

}

object WalletServiceLive {

  val layer: ZLayer[
    Quill.Postgres[SnakeCase] & WalletRepo & LedgerRepo & VoucherRepo,
    Nothing,
    WalletService
  ] =
    ZLayer.fromFunction(new WalletServiceLive(_, _, _, _))

}
