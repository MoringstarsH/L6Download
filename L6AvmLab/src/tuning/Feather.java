package cn.l6.avm;

final class Feather {
    // Signed offset relative to a 45° corner diagonal, in half-band units.
    static double weight(double offset){
        double t=ProjectionMath.clip(.5+.5*offset);
        return t*t*(3-2*t);
    }
}
