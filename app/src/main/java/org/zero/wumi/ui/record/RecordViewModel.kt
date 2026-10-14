package org.zero.wumi.ui.record

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.zero.wumi.data.local.entity.AccountEntity
import org.zero.wumi.data.local.entity.CategoryEntity
import org.zero.wumi.data.local.entity.CategoryType
import org.zero.wumi.data.local.entity.TxType
import org.zero.wumi.data.repo.AccountRepository
import org.zero.wumi.data.repo.CategoryRepository
import org.zero.wumi.data.repo.CurrencyRepository
import org.zero.wumi.data.repo.TransactionRepository
import org.zero.wumi.util.FxConverter
import org.zero.wumi.util.Money
import javax.inject.Inject
import kotlinx.coroutines.flow.first

/**
 * 记账表单的选择类状态（分类/账户/对方账户/备注/日期），合并为单一 MutableStateFlow——
 * coroutines 1.7+ 的 combine 最多 5 流，多字段并入一个流以占满最后一个位置。
 */
data class Selection(
    val categoryId: String? = null,
    val accountId: String? = null,
    val targetAccountId: String? = null,
    val note: String = "",
    val date: Long = 0L,               // 0 = 现在
    val fxRate: String? = null,        // 源账户外币汇率快照（1 外币 = ? CNY），本位币恒 null
)

/** 记一笔 UI 状态（spec §7.2）：类型/金额大字/分类宫格/账户/备注/日期 + canSave 门禁。 */
data class RecordUiState(
    val type: Int = TxType.EXPENSE,
    val amountText: String = "",
    val categories: List<CategoryEntity> = emptyList(),
    val accounts: List<AccountEntity> = emptyList(),
    val selectedCategoryId: String? = null,
    val selectedAccountId: String? = null,
    val selectedTargetAccountId: String? = null,
    val note: String = "",
    val date: Long = 0L,               // 0 = 现在
    val currency: String = "CNY",      // 当前选中账户币种（金额大字符号/折算条用），缺省本位币
    val fxRate: String? = null,        // 源账户外币汇率快照（折算条用），本位币恒 null
    val basePreviewMinor: Long? = null, // 折算条实时值：当前金额 × 当笔汇率（本位币最小单位），仅外币非空
    val canSave: Boolean = false,
)

/**
 * 记一笔 ViewModel（spec §7.2，3 秒记完一笔）：金额输入状态机 + 分类宫格 + 三类型切换。
 * 上游合并为 5 流：_type / _amount / categories / accounts / _selection。
 */
@OptIn(ExperimentalCoroutinesApi::class)
@HiltViewModel
class RecordViewModel @Inject constructor(
    private val txRepo: TransactionRepository,
    accountRepo: AccountRepository,
    categoryRepo: CategoryRepository,
    private val currencyRepo: CurrencyRepository,
) : ViewModel() {
    private val _type = MutableStateFlow(TxType.EXPENSE)
    private val _amount = MutableStateFlow("")
    private val _selection = MutableStateFlow(Selection())

    /** 记住上次分类（spec §7.2 智能预选：切类型时恢复） */
    private var lastExpenseCategoryId: String? = null
    private var lastIncomeCategoryId: String? = null

    /** 分类随类型联动（observeActive 已滤软删与归档）。 */
    private val categories = _type.flatMapLatest { t ->
        categoryRepo.observeActive(if (t == TxType.INCOME) CategoryType.INCOME else CategoryType.EXPENSE)
    }
    private val accounts = accountRepo.observeAll()

    val uiState: StateFlow<RecordUiState> =
        combine(_type, _amount, categories, accounts, _selection) { type, amount, cats, accs, sel ->
            val src = accs.find { it.id == sel.accountId }
            val tgt = accs.find { it.id == sel.targetAccountId }
            // 金额按当前账户币种解析小数位（JPY 0 位、缺省 2 位），canSave 与 save 同源
            val amountMinor = Money.parseToMinor(amount, Money.decimalsOf(src?.currency ?: "CNY"))
            RecordUiState(
                type = type,
                amountText = amount,
                categories = cats,
                accounts = accs,
                selectedCategoryId = sel.categoryId,
                selectedAccountId = sel.accountId,
                selectedTargetAccountId = sel.targetAccountId,
                note = sel.note,
                date = sel.date,
                currency = src?.currency ?: "CNY",
                fxRate = sel.fxRate,
                basePreviewMinor = sel.fxRate?.let { r -> amountMinor?.let { FxConverter.toBaseMinor(it, r) } },
                canSave = amountMinor?.let { it > 0 } == true
                        && sel.accountId != null
                        && (type == TxType.TRANSFER || cats.isEmpty() || sel.categoryId != null)
                        && (type != TxType.TRANSFER || (sel.targetAccountId != null && sel.targetAccountId != sel.accountId))
                        // 转账限同币种（v0.2）：目标账户币种须与源账户一致
                        && (type != TxType.TRANSFER || (src != null && tgt != null && tgt.currency == src.currency)),
            )
        }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), RecordUiState())

    /** 币种符号映射（code→symbol，来自 currencies 表；金额大字显示用），无符号币种由 UI 回退代码。 */
    val currencySymbols: StateFlow<Map<String, String>> = currencyRepo.observeAll()
        .map { list -> list.associate { it.code to it.symbol } }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyMap())

    /** 切换类型并恢复该类型上次的分类选择（智能预选，spec §7.2）。 */
    fun setType(t: Int) {
        _type.value = t
        _selection.update { it.copy(categoryId = if (t == TxType.INCOME) lastIncomeCategoryId else lastExpenseCategoryId) }
    }

    fun selectCategory(id: String?) {
        _selection.update { it.copy(categoryId = id) }
        if (_type.value == TxType.INCOME) lastIncomeCategoryId = id else lastExpenseCategoryId = id
    }

    /** 选源账户：同步切换选中并清旧汇率，再异步查汇率表填充外币快照（本位币恒 null）。 */
    fun selectAccount(id: String) {
        _selection.update { it.copy(accountId = id, fxRate = null) }
        viewModelScope.launch {
            val acc = accounts.first().find { it.id == id } ?: return@launch
            val rate = if (acc.currency == "CNY") null else currencyRepo.getByCode(acc.currency)?.rateToBase
            // 期间用户可能已切走，仅当仍是当前账户才回写
            _selection.update { if (it.accountId == id) it.copy(fxRate = rate) else it }
        }
    }

    fun selectTargetAccount(id: String) { _selection.update { it.copy(targetAccountId = id) } }

    /** 手改当笔汇率快照（折算条点按修改）；沿用 [selectAccount] 的 stale 守卫，账户已切走则丢弃。 */
    fun setFxRate(rate: String) {
        val accId = _selection.value.accountId ?: return
        _selection.update { if (it.accountId == accId) it.copy(fxRate = rate) else it }
    }

    fun setNote(s: String) { _selection.update { it.copy(note = s) } }

    fun setDate(millis: Long) { _selection.update { it.copy(date = millis) } }

    /** 金额状态机：≤9 位整数 + ≤2 位小数、单小数点、去前导零（spec §5.3 输入层限制）。 */
    fun inputDigit(c: Char) {
        val cur = _amount.value
        when {
            c == '.' -> if (!cur.contains('.')) _amount.value = if (cur.isEmpty()) "0." else "$cur."
            c.isDigit() -> {
                val hasDot = cur.contains('.')
                val intLen = if (hasDot) cur.substringBefore('.').length else cur.length
                val fracLen = if (hasDot) cur.substringAfter('.').length else 0
                when {
                    !hasDot && cur == "0" -> _amount.value = c.toString()   // 去前导零
                    !hasDot && intLen >= 9 -> Unit                          // 9 位整数上限
                    hasDot && fracLen >= 2 -> Unit                          // 2 位小数上限
                    else -> _amount.value = cur + c
                }
            }
        }
    }

    fun backspace() { _amount.value = _amount.value.dropLast(1) }

    fun clearAmount() { _amount.value = "" }

    /**
     * 保存当前笔（金额/账户非法则直接忽略，UI 由 canSave 兜底）；成功后只清金额/备注/日期、
     * 保留账户与分类选择，便于连续记账；经 [onDone] 回传 txId 供 Snackbar 撤销（spec §7.2）。
     * 币种/小数位取自选中账户；外币支出/收入把当笔汇率快照交仓库换算并落库（转账恒 1:1）。
     */
    fun save(onDone: (String) -> Unit) {
        val sel = _selection.value
        val accId = sel.accountId ?: return
        val type = _type.value
        viewModelScope.launch {
            val acc = accounts.first().find { it.id == accId } ?: return@launch
            val amount = Money.parseToMinor(_amount.value, Money.decimalsOf(acc.currency)) ?: return@launch
            val now = System.currentTimeMillis()
            val date = if (sel.date == 0L) now else sel.date
            val txId = when (type) {
                TxType.INCOME -> txRepo.addIncome(amount, acc.currency, accId, sel.categoryId, date, sel.note, fxRate = sel.fxRate ?: "1")
                TxType.TRANSFER -> {
                    // 运行时守卫：目标账户缺失或与转出相同则忽略（canSave 已挡，此处防程序化调用）
                    val target = sel.targetAccountId
                    if (target == null || target == accId) return@launch
                    // 跨币种运行时双保险（UI canSave 已限同币种）：目标账户币种须与源账户一致
                    val targetAcc = accounts.first().find { it.id == target } ?: return@launch
                    if (targetAcc.currency != acc.currency) return@launch
                    // v0.2 转账限同币种，本位币冗余恒按 1:1 记原币金额
                    txRepo.addTransfer(amount, acc.currency, amount, accId, target, date, sel.note)
                }
                else -> txRepo.addExpense(amount, acc.currency, accId, sel.categoryId, date, sel.note, fxRate = sel.fxRate ?: "1")
            }
            _amount.value = ""
            _selection.update { it.copy(note = "", date = 0L) }
            onDone(txId)
        }
    }
}
