package de.felixhertweck.otproxy.config;

public class ValueRangeConfig {
    private double min = 0;
    private double max = Integer.MAX_VALUE;

    public double getMin() {
        return min;
    }

    public void setMin(double min) {
        this.min = min;
    }

    public double getMax() {
        return max;
    }

    public void setMax(double max) {
        this.max = max;
    }
}
