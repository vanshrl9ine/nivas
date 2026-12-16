package com.nivas.relax;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import org.junit.jupiter.api.Test;
import org.springframework.data.elasticsearch.core.ElasticsearchOperations;
import org.springframework.data.elasticsearch.core.SearchHits;
import org.springframework.data.elasticsearch.core.query.Query;

import com.nivas.contracts.listing.Amenity;
import com.nivas.contracts.listing.Furnishing;
import com.nivas.contracts.listing.PropertyType;
import com.nivas.contracts.listing.SellerType;
import com.nivas.places.PlacesClient;
import com.nivas.search.PropertyQueryBuilder;
import com.nivas.search.PropertySearchService;
import com.nivas.search.SearchRequestBuilder;
import com.nivas.search.document.PropertyDocument;
import com.nivas.search.dto.SearchDtos.SearchRequest;
import com.nivas.stats.PlaceStatsService;

class RelaxationServiceTest {

    @Test
    @SuppressWarnings("unchecked")
    void neverRunsMoreThanSixCountsAndFillsTheRestWithRemovalsInOrder() {
        ElasticsearchOperations operations = mock(ElasticsearchOperations.class);
        List<List<? extends Query>> sent = new ArrayList<>();
        when(operations.multiSearch(anyList(), eq(PropertyDocument.class))).thenAnswer(call -> {
            List<? extends Query> queries = call.getArgument(0);
            sent.add(queries);
            List<SearchHits<PropertyDocument>> results = new ArrayList<>();
            for (int i = 0; i < queries.size(); i++) {
                SearchHits<PropertyDocument> hits = mock(SearchHits.class);
                // The search itself finds nothing; every changed one finds something.
                when(hits.getTotalHits()).thenReturn(i == 0 ? 0L : 5L);
                results.add(hits);
            }
            return results;
        });
        PropertySearchService search = mock(PropertySearchService.class);
        when(search.withCanonicalCity(any())).thenAnswer(call -> call.getArgument(0));
        PlacesClient places = mock(PlacesClient.class);
        PlacesClient.Locality origin = new PlacesClient.Locality("b-k", "k", "K", "b", 12.9, 77.6);
        when(places.locality(any(), eq("b-k"))).thenReturn(Optional.of(origin));
        PlaceStatsService stats = mock(PlaceStatsService.class);
        when(stats.nearest(eq(origin), anyInt())).thenReturn(List.of(new PlaceStatsService.Candidate(
                new PlacesClient.Locality("b-h", "h", "H", "b", 12.91, 77.64), 3.6)));
        RelaxationService service = new RelaxationService(operations, new PropertyQueryBuilder(), search, places,
                stats);

        SearchRequest everything = SearchRequestBuilder.request().city("b").localitySlugs("b-k")
                .bedrooms((short) 3).price("10000", "20000").propertyTypes(PropertyType.APARTMENT)
                .furnishing(List.of(Furnishing.FULLY_FURNISHED)).sellerType(SellerType.OWNER)
                .amenities(Amenity.GYM).build();
        var result = service.relax(everything);

        assertThat(sent).hasSize(1);
        assertThat(sent.get(0)).hasSize(RelaxationService.MAX_COUNTS);
        // Total, wider budget, nearby: three left for removals, in order.
        assertThat(result.removeFilters()).extracting(RelaxationDtos.RemoveFilter::param)
                .containsExactly("bedrooms", "maxPrice", "propertyTypes");
        assertThat(result.widenBudget().maxPrice()).isEqualByComparingTo("24000");
    }

    @Test
    void removalsFollowTheDocumentedOrderAndOnlyForFiltersPresent() {
        SearchRequest request = SearchRequestBuilder.request().city("b").sellerType(SellerType.AGENT)
                .bedrooms((short) 2, (short) 5).build();
        assertThat(RelaxationService.removals(request)).extracting(r -> r.param() + "=" + r.label())
                .containsExactly("bedrooms=2, 4+ BHK", "sellerType=Agents only");
        assertThat(RelaxationService.removals(SearchRequestBuilder.request().city("b").build())).isEmpty();
    }

    @Test
    void rupeesUseIndianGrouping() {
        assertThat(RelaxationService.rupees(new BigDecimal("500"))).isEqualTo("₹500");
        assertThat(RelaxationService.rupees(new BigDecimal("40000"))).isEqualTo("₹40,000");
        assertThat(RelaxationService.rupees(new BigDecimal("150000"))).isEqualTo("₹1,50,000");
        assertThat(RelaxationService.rupees(new BigDecimal("15000000"))).isEqualTo("₹1,50,00,000");
        assertThat(RelaxationService.rupees(new BigDecimal("1000"))).isEqualTo("₹1,000");
    }
}
