package qupath.ext.cidl;

import java.util.ArrayList;
import java.util.List;
import org.locationtech.jts.index.quadtree.Quadtree;
import qupath.lib.images.servers.ImageServer;
import qupath.lib.objects.PathObject;
import qupath.lib.regions.RegionRequest;
import qupath.lib.roi.interfaces.ROI;

/** Tile coordinates and ownership are in level-zero pixels. */
final class PredictionTiles {
    static final int MAX_SIDE=2048, MIN_SIDE=512, HALO=80;

    record Tile(RegionRequest request, int left,int top,int right,int bottom){
        boolean owns(double x,double y){
            return x>=left && x<right && y>=top && y<bottom;
        }
    }

    static int limit(ImageServer<?> server, int selected, long heap){
        // Estimate buffers retained for a multi-band source read, extracted floats and labels.
        long bytes=2L*server.nChannels()*server.getPixelType().getBytesPerPixel()+4L*selected+16;
        int side=MAX_SIDE;
        while(side>MIN_SIDE && bytes*side*side>heap/5)side/=2;
        return side;
    }

    static boolean retryable(String error){
        if(error==null)return false;
        String s=error.toLowerCase(java.util.Locale.ROOT);
        return s.contains("out of memory") || s.contains("outofmemoryerror") || s.contains("memoryerror")
                || s.contains("cannot allocate memory") || s.contains("can't allocate memory") || s.contains("std::bad_alloc")
                || s.contains("instanseg's rescaled region is too large");
    }

    static Tile bounds(ImageServer<?> server,ROI roi,double ds){
        if(!Double.isFinite(ds)||ds<=0)throw new IllegalArgumentException("Invalid prediction downsample.");
        var region=RegionRequest.createInstance(server.getPath(),ds,roi)
                .intersect2D(0,0,server.getWidth(),server.getHeight());
        if(region.getWidth()<=0||region.getHeight()<=0)throw new IllegalArgumentException("Empty prediction region.");
        return new Tile(region,region.getX(),region.getY(),region.getX()+region.getWidth(),region.getY()+region.getHeight());
    }

    static List<Tile> split(Tile tile, int side){
        var r=tile.request();
        double ds=r.getDownsample();
        long limit=(long)Math.floor(side*ds);
        if(r.getWidth()<=limit && r.getHeight()<=limit)return List.of(tile);
        long halo=(long)Math.ceil(HALO*ds),core=limit-2*halo;
        if(core<2)throw new IllegalArgumentException("The selected sampling produces an invalid tile size.");
        int nx=r.getWidth()<=limit?1:(int)((tile.right()-tile.left()+core-1)/core);
        int ny=r.getHeight()<=limit?1:(int)((tile.bottom()-tile.top()+core-1)/core);
        var tiles=new ArrayList<Tile>();
        for(int j=0;j<ny;j++)for(int i=0;i<nx;i++){
            int x0=tile.left()+(int)((long)(tile.right()-tile.left())*i/nx);
            int y0=tile.top()+(int)((long)(tile.bottom()-tile.top())*j/ny);
            int x1=tile.left()+(int)((long)(tile.right()-tile.left())*(i+1)/nx);
            int y1=tile.top()+(int)((long)(tile.bottom()-tile.top())*(j+1)/ny);
            int left=(int)Math.max(r.getX(),x0-halo),top=(int)Math.max(r.getY(),y0-halo);
            int right=(int)Math.min((long)r.getX()+r.getWidth(),x1+halo);
            int bottom=(int)Math.min((long)r.getY()+r.getHeight(),y1+halo);
            var request=RegionRequest.createInstance(r.getPath(),ds,left,top,right-left,bottom-top,r.getZ(),r.getT());
            tiles.add(new Tile(request,x0,y0,x1,y1));
        }
        return tiles;
    }

    @FunctionalInterface interface Predictor { List<PathObject> predict(RegionRequest request)throws Exception; }

    static List<PathObject> run(Job job,Tile region,int limit,boolean masks,Predictor predictor)throws Exception{
        var pending=new java.util.ArrayDeque<>(split(region,limit));
        var merged=new Merger(masks);
        int done=0;
        while(!pending.isEmpty()){
            job.check();
            var tile=pending.removeFirst();
            var smaller=split(tile,limit);
            if(smaller.size()>1){
                for(var t:smaller.reversed())pending.addFirst(t);
                continue;
            }
            job.log("Prediction · tile "+(done+1)+" of "+(done+pending.size()+1)+" · max "+limit+" px");
            List<PathObject> objects;
            try{objects=predictor.predict(tile.request());}
            catch(java.io.IOException failure){
                job.check();
                if(!retryable(failure.getMessage()))throw failure;
                // The worker has exited. Release its process and CUDA context before retrying.
                job.close();
                job.enableBatch();
                do {
                    if(limit<=MIN_SIDE)throw new java.io.IOException("Prediction failed even at the minimum tile size. "+failure.getMessage(),failure);
                    limit/=2;
                }while(split(tile,limit).size()==1);
                job.predictionLimit=limit;
                job.log("Retrying smaller prediction tiles · max "+limit+" px");
                pending.addFirst(tile);
                continue;
            }
            for(var object:objects)merged.add(tile,object);
            done++;
        }
        return merged.objects();
    }

    private record Candidate(Tile tile,ROI roi){}
    static final class Merger {
        private final Quadtree boundary=new Quadtree();
        private final List<PathObject> kept=new ArrayList<>();
        private final boolean masks;
        Merger(boolean masks){this.masks=masks;}
        void add(Tile tile,PathObject object){
            var roi=object.getROI();
            if(!tile.owns(roi.getCentroidX(),roi.getCentroidY()))return;
            // Small differences in predicted centroids can assign one instance to both sides.
            // Only compare masks crossing a seam, and never suppress neighbours within one tile.
            if(masks && (roi.getBoundsX()<tile.left() || roi.getBoundsY()<tile.top()
                    || roi.getBoundsX()+roi.getBoundsWidth()>tile.right()
                    || roi.getBoundsY()+roi.getBoundsHeight()>tile.bottom())){
                var geom=roi.getGeometry();
                var box=geom.getEnvelopeInternal();
                for(var hit:boundary.query(box)){
                    var other=(Candidate)hit;
                    if(other.tile()==tile)continue;
                    var g=other.roi().getGeometry();
                    if(g.getEnvelopeInternal().intersects(box) &&
                            geom.intersection(g).getArea()>0.5*Math.min(geom.getArea(),g.getArea()))return;
                }
                boundary.insert(box,new Candidate(tile,roi));
            }
            kept.add(object);
        }
        List<PathObject> objects(){return kept;}
    }
    private PredictionTiles(){}
}
