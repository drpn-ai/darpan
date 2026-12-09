package darpan.reconciliation.support

/**
 * DAR-BE-385: ec.entity.conditionFactory for {@link FakeEntityFacade}. A condition is a row test that
 * {@link FakeEntityFind#condition(FakeCondition)} adds to the finder's where conditions. It models makeCondition(field,
 * operator, value) with the operators FakeEntityFind knows (an unknown one throws) and makeCondition(list, AND|OR).
 */
class FakeConditionFactory {
    FakeCondition makeCondition(String field, Object operator, Object value) {
        Closure<Boolean> test = FakeEntityFind.fieldTest(operator, value)
        return new FakeCondition({ Map row -> test.call(row.get(field)) } as Closure<Boolean>)
    }

    FakeCondition makeCondition(List<FakeCondition> conditions, Object joinOperator) {
        String join = joinOperator instanceof Enum ? ((Enum) joinOperator).name() : String.valueOf(joinOperator)
        if (!(join in ["OR", "AND"])) throw new UnsupportedOperationException("FakeConditionFactory joins with AND or OR, not ${joinOperator}")
        List<FakeCondition> parts = new ArrayList<>(conditions)
        return new FakeCondition(join == "OR" ?
                { Map row -> parts.any { it.matches(row) } } as Closure<Boolean> :
                { Map row -> parts.every { it.matches(row) } } as Closure<Boolean>)
    }

    static class FakeCondition {
        final Closure<Boolean> test

        FakeCondition(Closure<Boolean> test) { this.test = test }

        boolean matches(Map row) { test.call(row) }
    }
}
