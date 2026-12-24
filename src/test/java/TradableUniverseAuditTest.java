import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.Arrays;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class TradableUniverseAuditTest {
    @Test
    void filtersUniverseToTheIntersectionOfBothListingSources() {
        Set<String> result = TradableUniverseAudit.intersectForTesting(
            Arrays.asList("CTLT", "ROKU", "MRO", "SWN"),
            Set.of("ROKU", "MRO"),
            Set.of("ROKU", "SWN"));

        assertEquals(Set.of("ROKU"), result);
    }

    @Test
    void parsesQuotedAlphaVantageCompanyNamesAndListingState() throws Exception {
        String csv = """
            symbol,name,exchange,assetType,ipoDate,delistingDate,status
            CTLT,"Catalent, Inc.",NYSE,Stock,2004-01-01,2024-12-18,Delisted
            ROKU,"Roku, Inc.",NASDAQ,Stock,2017-09-28,,Active
            GOOGL,"Alphabet Inc.",NASDAQ,Stock,2004-08-19,,Active
            BF.B,"Brown-Forman Corporation",NYSE,Stock,1969-01-01,,Active
            """;

        assertEquals(Set.of("CTLT"), TradableUniverseAudit.parseAlphaVantageListing(csv, "delisted"));
        assertEquals(Set.of("ROKU", "GOOGL", "BF.B"),
            TradableUniverseAudit.parseAlphaVantageListing(csv, "active"));
    }

    @Test
    void rejectsInvalidAlphaVantageListingResponseInsteadOfReplacingCache() {
        assertThrows(IOException.class,
            () -> TradableUniverseAudit.parseAlphaVantageListing("Note,API call frequency", "active"));
    }
}
