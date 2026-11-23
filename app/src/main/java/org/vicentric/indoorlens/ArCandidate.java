package org.vicentric.indoorlens;

/** Evidence for one static location, before it is allowed to become an anchor. */
record ArCandidate(String kind,String savedName,float[] world,int confirmations,int required) {
    static int requiredObservations(Findings.ObjectHit hit) {
        if (hit.isDoor()) return hit.score() >= .30f ? (hit.tentative() ? 3 : 2) : 0;
        if (hit.score() >= .55f) return 2;
        // A table already visible in the detector can qualify through repeated 3D agreement.
        if ("Table".equals(hit.label()) && hit.score() >= .40f) return 3;
        return 0;
    }

    boolean matches(ArCandidate previous,long gap) {
        return gap>0 && gap<=5000 && kind.equals(previous.kind())
            && savedName.equals(previous.savedName())
            && ArGeometry.distance(world,previous.world())<.3f;
    }
    ArCandidate continueFrom(ArCandidate previous,long gap) {
        return matches(previous,gap)?new ArCandidate(kind,savedName,world,
            previous.confirmations()+1,Math.max(required,previous.required())):this;
    }
    boolean confirmed(){return confirmations>=required;}
}
