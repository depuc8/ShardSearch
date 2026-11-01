package io.shardsearch.analysis;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class PorterStemmerTest {

    private final PorterStemmer stemmer = new PorterStemmer();

    /** Final outputs from Porter's reference vocabulary (voc.txt / output.txt). */
    @ParameterizedTest
    @CsvSource({
            "caresses,caress", "ponies,poni", "ties,ti", "caress,caress", "cats,cat",
            "feed,feed", "agreed,agre", "plastered,plaster", "bled,bled", "motoring,motor",
            "sing,sing", "conflated,conflat", "troubled,troubl", "sized,size", "hopping,hop",
            "tanned,tan", "falling,fall", "hissing,hiss", "fizzed,fizz", "failing,fail",
            "filing,file", "happy,happi", "sky,sky", "relational,relat", "conditional,condit",
            "rational,ration", "digitizer,digit", "vietnamization,vietnam", "predication,predic",
            "operator,oper", "feudalism,feudal", "decisiveness,decis", "hopefulness,hope",
            "callousness,callous", "triplicate,triplic", "formative,form", "formalize,formal",
            "electrical,electr", "hopeful,hope", "goodness,good", "revival,reviv",
            "allowance,allow", "inference,infer", "airliner,airlin", "gyroscopic,gyroscop",
            "adjustable,adjust", "defensible,defens", "irritant,irrit", "replacement,replac",
            "adjustment,adjust", "dependent,depend", "adoption,adopt", "communism,commun",
            "activate,activ", "homologous,homolog", "effective,effect", "bowdlerize,bowdler",
            "probate,probat", "rate,rate", "cease,ceas", "controlling,control", "roll,roll",
            "generalizations,gener", "oscillators,oscil", "connection,connect",
            "connections,connect", "connected,connect", "running,run", "abilities,abil",
            "university,univers", "universities,univers"
    })
    void stemsLikeReference(String word, String expected) {
        assertEquals(expected, stemmer.stem(word));
    }

    @ParameterizedTest
    @CsvSource({"a,a", "is,is", "1999,1999", "x86,x86", "café,café"})
    void leavesShortAndNonAlphaWordsAlone(String word, String expected) {
        assertEquals(expected, stemmer.stem(word));
    }
}
