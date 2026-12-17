package com.nivas.common.text;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

/** F-26 (BE1-18, UAT-217): contact details in a seller's text, and what is not one. */
class ContactDetailsTest {

    @ParameterizedTest
    @ValueSource(strings = {
            "Call 98 765 43210",
            "Call 9876543210 for a visit",
            "+91-98765-43210",
            "+91 98765 43210",
            "+919876543210",
            "091 98765 43210",
            "098765-43210",
            "(98765) 43210",
            "98.765.432.10",
            "9 8 7 6 5 4 3 2 1 0",
            "Contact: 98765/43210",
            "nine eight seven six five four three two one zero",
            "Nine Eight Seven Six Five, four three two one zero",
            "nine eight double seven six five four three two one",
            "98765 four three two one zero",
            "ｃａｌｌ ９８７６５４３２１０",
            "call 98765​43210",
            "Owner number is 7 0 2 2 8 8 1 1 4 4, call after six",
            "९८७६५४३२१० call",
            "Call 98,76,54,32,10",
            "Call 9876,543,210",
            "Call 98765,43,210",
            "Call 98,765,43,210",
            "Call 98765 43,210",
            "Call 9876 543 210",
            "Call 987-654-3210",
            "Call 98765, 43210",
            "Chennai 600040, call 9876543210",
            // DEC-106 (a): brackets and a leading +91 or 0, in the common layouts.
            "(987) 654-3210",
            "WhatsApp (987) 654-3210",
            "+91 (98765) 43210",
            "098765-43210",
            "(98765) 43210",
            "+91 (987) 654 3210",
            "Call (+91) 98765-43210",
            "0 98765 43210",
            "+91 987 654 3210",
            // DEC-106 (b): landlines with an STD code.
            "080 4123 4567",
            "022-2345 6789",
            "Office (080) 4123 4567",
            "011-23456789",
            "0484 2345678",
            "04652 234567",
            "Landline 08041234567",
            // DEC-115 (b): 3-3-4 and 4-3-3 with a separator padded by whitespace.
            "Call 987 - 654 - 3210",
            "987  654  3210",
            "9876 - 543 - 210",
            "Call 987 . 654 . 3210",
            "987, 654, 3210",
            "080 - 4123 - 4567",
            // fe1's DEC-115 (b) vectors (web 8dc472d).
            "Call 987 / 654 / 3210",
            "Call 987, 654, 3210",
            "Call (987) - 654 - 3210",
            // DEC-115 (i): a unit only counts right after the run, and only for 3-3-4 and 4-3-3.
            "Call 987 654 3210 about the 1200 sqft flat",
            "98765 43210 sqft",
            "987 654 3210, call for sqft details",
    })
    void phoneNumbersAreFound(String text) {
        assertThat(ContactDetails.find(text)).as(text).contains(ContactDetails.Kind.PHONE);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "Mail priya.s@example.in for details | EMAIL",
            "priya dot s at gmail dot com | EMAIL",
            "write to priya (at) gmail (dot) com | EMAIL",
            "priya [at] gmail [dot] com | EMAIL",
            "See https://example.com/flat | LINK",
            "More photos on www.example.com | LINK",
            "Listed also on mybroker.in | LINK",
            "chat at wa.me/919876543210 | LINK",
            "priya {at} gmail {dot} com | EMAIL",
            "priya <at> gmail <dot> com | EMAIL",
            "Flat 2, priya{at}gmail{dot}com | EMAIL",
            "priya<at>gmail.com | EMAIL",
            "priya (at) gmail <dot> com | EMAIL",
            "WhatsApp me for photos | MESSAGING",
            "Whatsapp: available all day | MESSAGING",
            "message on WhatsApp for a visit | MESSAGING",
    })
    void otherContactDetailsAreFound(String text, ContactDetails.Kind kind) {
        assertThat(ContactDetails.find(text)).as(text).contains(kind);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "1200 sqft carpet, 1450 sqft built-up, 3 BHK",
            "Rent ₹45,000 a month, deposit ₹2,70,000",
            "Price 1,25,00,000 negotiable",
            "Rent 65000-70000 depending on furnishing",
            "Expected 75,00,000 / 80,00,000",
            "PIN 560034, built in 2019, renovated 2023",
            "Flat 12, 9th floor of 14, 2 lifts, 4 wheeler parking",
            "Near Koramangala.In the evening the street is quiet",
            "Five minutes from the metro, two parks nearby, one covered parking",
            "Maintenance 3500 per month, 6 months deposit, available from 1 January 2027",
            "RERA PRM/KA/RERA/1251/309/PR/180209/001539",
            "Society has a WhatsApp group for residents",
            "Distance: 2.5 km to Silk Board, 1.2 km to Forum Mall",
            "Areas 1100 1250 1400 1600 sqft available",
            "Anna Nagar, Chennai 600040, 1200 sqft",
            "Chennai - 600040. 1200 sqft",
            "Velachery, Chennai 600042, built 2019",
            "Chennai 600042 2019",
            "Pincode: 700091 | 1150 sqft | 2 BHK",
            "Salt Lake, Kolkata 700091, 2021 construction",
            "Kochi 682024, 1600 sqft",
            "Kakkanad, Kochi 682030 - 1850 sq ft",
            "Unit sizes 750 / 950 / 1250 sq ft",
            "Carpet area options 650, 850, 1100 sqft",
            "Price range 45,00,000 - 98,50,000",
            "Rent 68,500 to 72,500 a month",
            // DEC-106: the brackets and landline rules leave these alone.
            "Plot area (1200) 1500 sqft",
            "Floors 0, 1, 2 and 3; 1200 sqft each",
            "Sizes 0800-1200 sqft",
            "RERA P51800012345",
            "RERA PRM/KA/RERA/1251/309/PR/171014/000287",
            // DEC-115 (b): area lists stay area lists with padded separators.
            "Chennai 600040 1200 sqft",
            "1200 - 1500 - 1800 sqft",
            "Sizes 650 - 850 - 1100 sqft",
            "Sizes 750  950  1250 sq ft",
            "Sizes 1200  1500  1800 sqft",
            // DEC-115 (i): 3-3-4 and 4-3-3 runs right before an area unit are sizes.
            "Plots of 650 850 1250 sq yds",
            "Options 750, 950, 1250 sq. ft",
            "Options 750, 950, 1250, sq.ft",
            "Sizes 650 / 870 / 1120 square feet",
            "Carpet 7250, 850, 990 sqm",
            "Land 650 850 1120 cents",
            "Plots 650 850 1120 gaj",
            "Plots 650 850 1120 Guntha",
            "Farm plots 650 850 1120 acres",
            "Studios 650 - 820 - 1140 SFT",
            "Units 650, 850, 1120 square metres",
    })
    void ordinaryListingTextIsNot(String text) {
        assertThat(ContactDetails.find(text)).as(text).isEmpty();
    }

    /** DEC-99a, DEC-106 (c): a mobile split six and four reads like a PIN code and an area, and is not found. */
    @ParameterizedTest
    @ValueSource(strings = { "Call 987654 3210", "987654 3210" })
    void theSixAndFourSplitIsAKnownGap(String text) {
        assertThat(ContactDetails.find(text)).as(text).isEmpty();
    }
}
