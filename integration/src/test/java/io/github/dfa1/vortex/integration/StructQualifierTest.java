package io.github.dfa1.vortex.integration;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/// A struct column reference is qualified with its table's alias, else its name, outside quoted
/// strings only: the runner's regex rewrote a string constant, and qualified an aliased table by the
/// name the alias hides.
class StructQualifierTest {

    @ParameterizedTest(name = "{0}")
    @CsvSource(delimiter = '|', value = {
            "SELECT v FROM \"vtx\".\"t\" WHERE person.age > 1         | SELECT v FROM \"vtx\".\"t\" WHERE \"t\".person.age > 1",
            "SELECT p.person.name FROM \"vtx\".\"t\" AS p             | SELECT p.person.name FROM \"vtx\".\"t\" AS p",
            "SELECT person.name FROM \"vtx\".\"t\" AS p               | SELECT p.person.name FROM \"vtx\".\"t\" AS p",
            "SELECT person.name FROM \"vtx\".\"t\" p                  | SELECT p.person.name FROM \"vtx\".\"t\" p",
            "SELECT v FROM \"vtx\".\"t\" WHERE note = 'person.x'      | SELECT v FROM \"vtx\".\"t\" WHERE note = 'person.x'",
            "SELECT v FROM \"vtx\".\"t\" WHERE person.n = 'it''s'     | SELECT v FROM \"vtx\".\"t\" WHERE \"t\".person.n = 'it''s'",
            "SELECT person.n FROM \"vtx\".\"t\" ORDER BY person.n     | SELECT \"t\".person.n FROM \"vtx\".\"t\" ORDER BY \"t\".person.n"})
    void qualifiesStructColumns(String sql, String expected) {
        // Given — table t, whose struct column is person

        // When
        String result = StructQualifier.qualify(sql, Map.of("t", List.of("person")));

        // Then
        assertThat(result).isEqualTo(expected);
    }
}
