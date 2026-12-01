package dev.learning.limiter;

public enum Operation {
    STANDARD(1),
    EXPENSIVE(3);

    private final int cost;

    Operation(int cost) {
        this.cost = cost;
    }

    public int cost() {
        return cost;
    }
}
