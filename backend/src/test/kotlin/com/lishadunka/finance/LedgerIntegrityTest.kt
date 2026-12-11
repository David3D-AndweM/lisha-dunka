package com.lishadunka.finance

import com.lishadunka.shared.CurrencyCode
import com.lishadunka.shared.DomainException
import com.lishadunka.shared.ErrorCode
import com.lishadunka.shared.Money
import com.lishadunka.support.IntegrationTest
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.dao.DataAccessException
import org.springframework.transaction.support.TransactionTemplate
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** EV-08: unbalanced, edited and unreferenced-reversal postings are all rejected. */
class LedgerIntegrityTest : IntegrationTest() {

    @Autowired lateinit var ledger: LedgerService
    @Autowired lateinit var tx: TransactionTemplate

    private val zmw = CurrencyCode.of("ZMW")
    private val usd = CurrencyCode.of("USD")

    private fun accounts(): Pair<LedgerAccount, LedgerAccount> {
        val suffix = UUID.randomUUID().toString().take(8).uppercase()
        return ledger.openAccount("ROYALTY_EXPENSE:$suffix", "Royalty expense", AccountType.EXPENSE, zmw) to
            ledger.openAccount("ARTIST_PAYABLE:$suffix", "Artist payable", AccountType.LIABILITY, zmw)
    }

    private fun accrual(expense: LedgerAccount, payable: LedgerAccount, amount: Long, key: String = UUID.randomUUID().toString()) =
        JournalRequest(
            businessReference = "ROYALTY_RUN:test",
            idempotencyKey = key,
            description = "Royalty accrual",
            actor = "test",
            lines = listOf(
                JournalLine(expense.id, zmw, Side.DEBIT, amount),
                JournalLine(payable.id, zmw, Side.CREDIT, amount),
            ),
        )

    @Test
    fun `balanced journal posts and balances derive from lines`() {
        val (expense, payable) = accounts()

        ledger.post(accrual(expense, payable, 60_000))

        assertEquals(Money(60_000, zmw), ledger.balance(expense.id))
        assertEquals(Money(60_000, zmw), ledger.balance(payable.id))
    }

    @Test
    fun `unbalanced journals are rejected by the domain model`() {
        val (expense, payable) = accounts()
        assertFailsWith<IllegalArgumentException> {
            JournalRequest("r", "k-${UUID.randomUUID()}", "d", "t", listOf(JournalLine(expense.id, zmw, Side.DEBIT, 100), JournalLine(payable.id, zmw, Side.CREDIT, 99)))
        }
    }

    @Test
    fun `the database rejects unbalanced journals even when the service is bypassed`() {
        val (expense, payable) = accounts()
        val txId = UUID.randomUUID()

        assertFailsWith<DataAccessException> {
            tx.executeWithoutResult {
                jdbc.sql("insert into finance.journal_transactions (id, business_reference, idempotency_key, request_hash, description, actor) values (:id, 'r', :k, 'h', 'd', 't')")
                    .param("id", txId).param("k", "raw-$txId").update()
                jdbc.sql("insert into finance.journal_lines (transaction_id, account_id, currency, side, amount_minor) values (:tx, :a, 'ZMW', 'D', 100), (:tx, :b, 'ZMW', 'C', 1)")
                    .param("tx", txId).param("a", expense.id).param("b", payable.id).update()
            }
        }
        assertEquals(0, jdbc.sql("select count(*) from finance.journal_transactions where id = :id").param("id", txId).query(Int::class.java).single())
    }

    @Test
    fun `posted lines cannot be updated, deleted or appended to`() {
        val (expense, payable) = accounts()
        val posted = ledger.post(accrual(expense, payable, 500))

        assertFailsWith<DataAccessException> {
            jdbc.sql("update finance.journal_lines set amount_minor = 1 where transaction_id = :id").param("id", posted.id).update()
        }
        assertFailsWith<DataAccessException> {
            jdbc.sql("delete from finance.journal_transactions where id = :id").param("id", posted.id).update()
        }
        assertFailsWith<DataAccessException> {
            jdbc.sql("insert into finance.journal_lines (transaction_id, account_id, currency, side, amount_minor) values (:tx, :a, 'ZMW', 'D', 5), (:tx, :b, 'ZMW', 'C', 5)")
                .param("tx", posted.id).param("a", expense.id).param("b", payable.id).update()
        }
        assertEquals(Money(500, zmw), ledger.balance(payable.id))
    }

    @Test
    fun `a line in a currency other than its account's currency is rejected`() {
        val (expense, payable) = accounts()
        assertFailsWith<DataAccessException> {
            ledger.post(
                JournalRequest("r", "k-${UUID.randomUUID()}", "d", "t", listOf(JournalLine(expense.id, usd, Side.DEBIT, 10), JournalLine(payable.id, usd, Side.CREDIT, 10))),
            )
        }
    }

    @Test
    fun `reversal is a linked compensating journal and can only happen once`() {
        val (expense, payable) = accounts()
        val original = ledger.post(accrual(expense, payable, 1_000))

        val reversal = ledger.reverse(original.id, "statement correction", "finance-op", "rev-${original.id}")

        assertEquals(original.id, reversal.reversesTransactionId)
        assertEquals(Money(0, zmw), ledger.balance(payable.id))
        assertEquals(reversal, ledger.reverse(original.id, "statement correction", "finance-op", "rev-${original.id}"))
        assertFailsWith<DataAccessException> { ledger.reverse(original.id, "again", "finance-op", "rev2-${original.id}") }
        val ex = assertFailsWith<DomainException> { ledger.reverse(reversal.id, "undo", "finance-op", "rev-${reversal.id}") }
        assertEquals(ErrorCode.CONFLICT, ex.code)
    }

    @Test
    fun `retry with the same idempotency key is a no-op and a reused key with different content is rejected`() {
        val (expense, payable) = accounts()
        val key = "accrual-${UUID.randomUUID()}"
        val first = ledger.post(accrual(expense, payable, 700, key))
        val retry = ledger.post(accrual(expense, payable, 700, key))

        assertEquals(first.id, retry.id)
        assertEquals(Money(700, zmw), ledger.balance(payable.id))
        val ex = assertFailsWith<DomainException> { ledger.post(accrual(expense, payable, 701, key)) }
        assertEquals(ErrorCode.IDEMPOTENCY_KEY_REUSED, ex.code)
        assertTrue(ledger.balance(payable.id).amountMinor == 700L)
    }
}
