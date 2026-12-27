package scboardgame.server.replay;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class JsonDeltaTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            {"a":1,"b":[1,2]}   | {"a":2,"b":[1,2]}      | [1,{"a":[0,2]}]
            {"a":1,"b":2}       | {"b":2,"c":null}       | [1,{"c":[0,null]},["a"]]
            {"a":null}          | {"a":{"b":1}}          | [1,{"a":[0,{"b":1}]}]
            [1,2,3]             | [1,5]                  | [2,2,{"1":[0,5]}]
            [{"x":1}]           | [{"x":2},null]         | [2,2,{"0":[1,{"x":[0,2]}],"1":[0,null]}]
            [1]                 | {"0":1}                | [0,{"0":1}]
            """)
    void saysWhatChanged(String before, String after, String delta) throws Exception {
        JsonNode from = MAPPER.readTree(before);
        JsonNode to = MAPPER.readTree(after);

        assertEquals(MAPPER.readTree(delta), JsonDelta.between(from, to));
        assertEquals(to, Deltas.apply(from, JsonDelta.between(from, to)));
    }

    @Test
    void equalTreesHaveNoDelta() throws Exception {
        assertNull(JsonDelta.between(MAPPER.readTree("{\"a\":[1]}"), MAPPER.readTree("{\"a\":[1]}")));
    }
}
