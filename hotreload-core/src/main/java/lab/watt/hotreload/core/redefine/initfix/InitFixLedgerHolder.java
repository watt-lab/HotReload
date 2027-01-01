package lab.watt.hotreload.core.redefine.initfix;

/**
 * 台账持有者：允许测试注入可缩短 TTL 的台账实例。
 */
final class InitFixLedgerHolder {

    private static volatile InitFixLedger ledger = new InitFixLedger();

    private InitFixLedgerHolder() {
    }

    static InitFixLedger ledger() {
        return ledger;
    }

    static void setLedger(InitFixLedger ledger) {
        if (ledger != null) {
            InitFixLedgerHolder.ledger = ledger;
        }
    }
}
