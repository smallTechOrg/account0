package com.account0.gst;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.temporal.ChronoUnit;
import java.util.*;

/**
 * Phase 11 (#4): pure ITC reversal arithmetic. Heads are always {IGST, CGST, SGST, Cess} in paise.
 * Rule 42 (inputs / input services): C2 = common credit; D1 = (E / F) x C2 per head, E = exempt (nil, exempt, non-GST) turnover of the
 * period, F = total turnover of the period (zero-rated exports count in F, not in E). Credit used exclusively for exempt supplies (T2) is
 * reversed in full. Rule 43 (capital goods): each common capital good's credit A gives Tm = A / 60 for 60 months from its claim month;
 * Te = (E / F) x sum(Tm) is reversed each month. Rule 37: ITC of an invoice not paid (value + tax) within 180 days of its date is reversed
 * in proportion to the unpaid part, in the return for the period immediately following the 180 days (4B(2)); re-claimed when paid (4A(5), shown in 4D(1)).
 * Formulas confirmed against CBIC rule text and commentary (P11); the Rule 43 Tr/Tm wording and the Rule 37 timing are interpretations: verify with CA.
 */
public final class ItcReversals {
    private ItcReversals() {}

    static long ratio(long v, long num, long den) {
        if (den == 0) return 0;
        return BigDecimal.valueOf(v).multiply(BigDecimal.valueOf(num)).divide(BigDecimal.valueOf(den), 0, RoundingMode.HALF_UP).longValue();
    }
    public static long[] scale(long[] heads, long num, long den) {
        long[] o = new long[4];
        for (int i = 0; i < 4; i++) o[i] = ratio(heads[i], num, den);
        return o;
    }

    /** Rule 42 D1 per head. */
    public static long[] rule42D1(long[] commonCredit, long exemptTurnover, long totalTurnover) {
        if (exemptTurnover <= 0 || totalTurnover <= 0) return new long[4];
        return scale(commonCredit, Math.min(exemptTurnover, totalTurnover), totalTurnover);
    }

    /** Months from the claim month to the return period (0 = same month). */
    public static long monthsSince(String claimPeriod, String period) { return ChronoUnit.MONTHS.between(YearMonth.parse(claimPeriod), YearMonth.parse(period)); }

    /** Rule 43 Tm per head of one capital good in a period: A/60 while 0 <= months since claim < 60, else 0. */
    public static long[] rule43Tm(long[] credit, String claimPeriod, String period) {
        long m = monthsSince(claimPeriod, period);
        if (m < 0 || m >= 60) return new long[4];
        return scale(credit, 1, 60);
    }

    /** Rule 37: first day after the 180-day period, and the return period in which the reversal is reported. */
    public static LocalDate rule37Deadline(String invoiceDate) { return LocalDate.parse(invoiceDate).plusDays(180); }
    public static String rule37ReversalPeriod(String invoiceDate) { return LocalDate.parse(invoiceDate).plusDays(181).toString().substring(0, 7); }

    /** Proportionate reversal: ITC x unpaid / payable (nothing when unpaid <= ₹1). */
    public static long[] rule37Reversal(long[] itc, long payable, long paidByDeadline) {
        long unpaid = payable - paidByDeadline;
        if (payable <= 0 || unpaid <= 100) return new long[4];
        return scale(itc, unpaid, payable);
    }

    /** Re-claim in a period: the reversed ITC x (paid this period after the deadline) / unpaid at the deadline, capped at what is still reversed. */
    public static long[] rule37Reclaim(long[] reversed, long unpaidAtDeadline, long paidBeforePeriod, long paidInPeriod) {
        if (unpaidAtDeadline <= 0 || paidInPeriod <= 0) return new long[4];
        long before = Math.min(paidBeforePeriod, unpaidAtDeadline), upto = Math.min(paidBeforePeriod + paidInPeriod, unpaidAtDeadline);
        long[] a = scale(reversed, upto, unpaidAtDeadline), b = scale(reversed, before, unpaidAtDeadline), o = new long[4];
        for (int i = 0; i < 4; i++) o[i] = a[i] - b[i];
        return o;
    }

    public static long[] add(long[] a, long[] b) { long[] o = new long[4]; for (int i = 0; i < 4; i++) o[i] = a[i] + b[i]; return o; }
    public static boolean zero(long[] a) { return a[0] == 0 && a[1] == 0 && a[2] == 0 && a[3] == 0; }
}
