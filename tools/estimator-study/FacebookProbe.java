package com.facebook.network.connectionclass;

import java.io.BufferedReader;
import java.io.InputStreamReader;

public final class FacebookProbe {
    public static void main(String[] args) throws Exception {
        BufferedReader input = new BufferedReader(new InputStreamReader(System.in));
        for (String line; (line = input.readLine()) != null;) {
            ExponentialGeometricAverage ema = new ExponentialGeometricAverage(0.05);
            String separator = "";
            for (String value : line.split(" ")) {
                ema.addMeasurement(Double.parseDouble(value));
                System.out.print(separator + Double.toString(ema.getAverage()));
                separator = " ";
            }
            System.out.println();
        }
    }
}
