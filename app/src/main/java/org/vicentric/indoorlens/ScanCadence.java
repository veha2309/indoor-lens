package org.vicentric.indoorlens;

/** Android thermal status values: 2 moderate, 3 severe, 4 critical. */
final class ScanCadence {
    static long nextReady(long start,long finished,int thermal,boolean batterySaver,boolean ar) {
        long interval=ar?750:650, idle=ar?150:80;
        if(thermal>=2){interval=ar?1100:1000;idle=200;}
        if(batterySaver){interval=Math.max(interval,1600);idle=Math.max(idle,500);}
        if(thermal>=3){interval=2200;idle=1000;}
        if(thermal>=4){interval=4000;idle=2400;}
        return Math.max(start+interval,finished+idle);
    }
}
