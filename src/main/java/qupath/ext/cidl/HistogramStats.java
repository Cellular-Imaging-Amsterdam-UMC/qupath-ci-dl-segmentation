package qupath.ext.cidl;

import qupath.lib.measurements.MeasurementList;

import java.util.List;

/** Thread-confined scratch for exact order statistics on unsigned integer samples. */
final class HistogramStats {
    private final int bytes;
    private final int[] bins;
    private final int[] high = new int[256];
    private int[] values = new int[0];

    HistogramStats(int bytes) {
        if (bytes != 1 && bytes != 2) throw new IllegalArgumentException("Expected 8 or 16-bit samples.");
        this.bytes = bytes;
        bins = new int[1 << (bytes * 8)];
    }

    void write(byte[] raw, int[] counts, int channels, List<String> names, MeasurementList list) {
        // Sample layout: exclusive nucleus, shared pixels, cytoplasm. The nucleus
        // and cell both include shared pixels. Detections have just one slice.
        int column = 0;
        for (int part=0; part<counts.length; part++) {
            int first = 0, size = counts[0];
            if (counts.length == 3) {
                switch (part) {
                    case 0 -> size = counts[0] + counts[1];
                    case 1 -> { first = counts[0] + counts[1]; size = counts[2]; }
                    case 2 -> { first = counts[0]; size = counts[1] + counts[2]; }
                }
            }
            if (size > values.length) values = new int[size];
            for (int c=0; c<channels; c++) {
                if (size == 0) {
                    for (int i=0; i<6; i++) list.put(names.get(column++), Double.NaN);
                    continue;
                }
                long total=0;
                int min=bins.length, max=0;
                int at = (first * channels + c) * bytes;
                for (int i=0; i<size; i++, at+=channels*bytes) {
                    int x = raw[at] & 255;
                    if (bytes==2) x |= (raw[at+1] & 255) << 8;
                    values[i]=x;
                    total+=x;
                    min=Math.min(min,x);
                    max=Math.max(max,x);
                    bins[x]++;
                    high[x >> 8]++;
                }
                double mean=total/(double)size;
                double variance=0;
                for (int i=0; i<size; i++) {
                    double diff=values[i]-mean;
                    variance+=diff*diff;
                }
                variance/=Math.max(1,size-1);
                int lower=select((size-1)/2);
                double median=(size & 1)==1 ? lower : (lower+select(size/2))*0.5;
                // Clear only occupied bins before the next channel.
                for (int i=0; i<size; i++) {
                    bins[values[i]]=0;
                    high[values[i] >> 8]=0;
                }
                list.put(names.get(column++),mean);
                list.put(names.get(column++),median);
                list.put(names.get(column++),min);
                list.put(names.get(column++),max);
                list.put(names.get(column++),Math.sqrt(variance));
                list.put(names.get(column++),variance);
            }
        }
    }

    private int select(int rank) {
        int page=0;
        while (rank>=high[page]) rank-=high[page++];
        int value=page << 8;
        while (rank>=bins[value]) rank-=bins[value++];
        return value;
    }
}
