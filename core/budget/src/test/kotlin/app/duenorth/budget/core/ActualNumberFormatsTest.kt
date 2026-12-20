package app.duenorth.budget.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The number formats desktop Actual offers today, read and written the way Actual writes them. */
class ActualNumberFormatsTest {
    private val usd = Currencies.byCode("USD")!!

    private fun shown(
        minor: Long,
        format: String,
        hide: Boolean = false,
    ) = MoneyFormat.format(minor, usd, FormatOptions(hideFraction = hide, numberFormat = format))

    @Test
    fun eachActualFormatIsWrittenWithItsOwnSeparators() {
        assertEquals("$1\u202F234\u202F567,89", shown(123_456_789, FormatOptions.NUMBER_SPACE_COMMA))
        assertEquals("$1\u2019234\u2019567.89", shown(123_456_789, FormatOptions.NUMBER_APOSTROPHE_DOT))
        assertEquals("$12,34,567.89", shown(123_456_789, FormatOptions.NUMBER_COMMA_DOT_IN))
        assertEquals("$1,000.00", shown(100_000, FormatOptions.NUMBER_COMMA_DOT_IN))
        assertEquals("$1,00,000.00", shown(10_000_000, FormatOptions.NUMBER_COMMA_DOT_IN))
        assertEquals("$999.00", shown(99_900, FormatOptions.NUMBER_COMMA_DOT_IN))
    }

    @Test
    fun aCommaTypedInSpaceCommaIsTheDecimalPoint() {
        // Read as comma-dot, "12,50" was 1250 dollars: a hundred times the amount typed.
        assertEquals(1_250L, MoneyParse.parseMagnitude("12,50", 2, FormatOptions.NUMBER_SPACE_COMMA))
        assertEquals(1_250L, MoneyParse.parseMagnitude("12.50", 2, FormatOptions.NUMBER_SPACE_COMMA))
        assertEquals(123_450L, MoneyParse.parseMagnitude("1\u202F234,50", 2, FormatOptions.NUMBER_SPACE_COMMA))
        assertEquals(123_450L, MoneyParse.parseMagnitude("1234,5", 2, FormatOptions.NUMBER_SPACE_COMMA))
        assertTrue(MoneyInput.accepts("12,5", FormatOptions.NUMBER_SPACE_COMMA))
        assertFalse(MoneyInput.accepts("12,555", FormatOptions.NUMBER_SPACE_COMMA))
        assertFalse(MoneyInput.accepts("1,2,5", FormatOptions.NUMBER_SPACE_COMMA))
        assertEquals(",", MoneyMath.decimalPoint(FormatOptions.NUMBER_SPACE_COMMA))
        assertEquals(2_000L, MoneyMath.evaluate("12,50+7,5", FormatOptions.NUMBER_SPACE_COMMA, 2))
    }

    @Test
    fun apostropheAndIndianFormatsRead() {
        assertEquals(123_450L, MoneyParse.parseMagnitude("1\u2019234.50", 2, FormatOptions.NUMBER_APOSTROPHE_DOT))
        assertEquals(123_450L, MoneyParse.parseMagnitude("1'234.50", 2, FormatOptions.NUMBER_APOSTROPHE_DOT))
        assertEquals(10_000_050L, MoneyParse.parseMagnitude("1,00,000.50", 2, FormatOptions.NUMBER_COMMA_DOT_IN))
    }

    @Test
    fun aBoxStartsWithTextItCanTakeBack() {
        listOf(
            FormatOptions.NUMBER_SPACE_COMMA to "1234,50",
            FormatOptions.NUMBER_APOSTROPHE_DOT to "1234.50",
            FormatOptions.NUMBER_COMMA_DOT_IN to "1,234.50",
        ).forEach { (format, text) ->
            val boxed = MoneyParse.editText(123_450, 2, FormatOptions(numberFormat = format))
            assertEquals(text, boxed)
            assertTrue(format, MoneyInput.accepts(boxed, format))
            assertEquals(format, 123_450L, MoneyParse.parseMagnitude(boxed, 2, format))
        }
        assertEquals("1,00,000.00", MoneyParse.editText(10_000_000, 2, FormatOptions(numberFormat = FormatOptions.NUMBER_COMMA_DOT_IN)))
    }

    @Test
    fun hiddenDecimalsRoundAsActualDoes() {
        // Actual's Intl formatter rounds a hidden fraction; cutting it showed $12.99 as $12.
        assertEquals("$13", shown(1_299, FormatOptions.NUMBER_COMMA_DOT, hide = true))
        assertEquals("$12", shown(1_249, FormatOptions.NUMBER_COMMA_DOT, hide = true))
        assertEquals("$13", shown(1_250, FormatOptions.NUMBER_COMMA_DOT, hide = true))
        assertEquals("-$13", shown(-1_250, FormatOptions.NUMBER_COMMA_DOT, hide = true))
        assertEquals("$1,000", shown(99_950, FormatOptions.NUMBER_COMMA_DOT, hide = true))
    }

    @Test
    fun theOfferedFormatsAreActualsOwn() {
        assertEquals(
            listOf("comma-dot", "dot-comma", "space-comma", "apostrophe-dot", "comma-dot-in"),
            FormatOptions.ACTUAL_FORMATS,
        )
    }
}
