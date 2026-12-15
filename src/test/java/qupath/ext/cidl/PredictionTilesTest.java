package qupath.ext.cidl;

import org.junit.jupiter.api.Test;
import qupath.lib.regions.RegionRequest;
import qupath.lib.regions.ImagePlane;
import qupath.lib.objects.PathObjects;
import qupath.lib.roi.ROIs;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import static org.junit.jupiter.api.Assertions.*;

class PredictionTilesTest {
    private static PredictionTiles.Tile region(int w,int h,double ds) {
        return new PredictionTiles.Tile(RegionRequest.createInstance("test",ds,37,29,w,h,2,3),37,29,w+37,h+29);
    }
    @Test void boundedCoreCoverageAndPlane(){
        for(double ds:new double[]{1,1.5,2,3.7}){
            var tiles=PredictionTiles.split(region(22218,9418,ds),2048);
            if(ds==1)assertEquals(60,tiles.size());
            long area=0;
            for(var tile:tiles){
                var r=tile.request();
                assertEquals(2,r.getZ());assertEquals(3,r.getT());
                assertTrue(r.getWidth()<=2048*ds && r.getHeight()<=2048*ds);
                assertTrue(tile.owns(tile.left(),tile.top()));
                assertFalse(tile.owns(tile.right(),tile.bottom()));
                area+=(long)(tile.right()-tile.left())*(tile.bottom()-tile.top());
            }
            assertEquals(22218L*9418,area);
        }
        assertEquals(1,PredictionTiles.split(region(2008,2008,1),2048).size());
    }

    @Test void fallbackOnlyRetriesFailedWork() throws Exception {
        var requests=new ArrayList<RegionRequest>();
        var job=new Job(ignored->{},true);
        var result=PredictionTiles.run(job,region(4000,800,1),2048,true,r->{
            requests.add(r);
            if(requests.size()==2)throw new IOException("CUDA out of memory");
            return List.of(PathObjects.createDetectionObject(ROIs.createRectangleROI(
                    r.getX()+r.getWidth()/2.0,r.getY()+r.getHeight()/2.0,12,10,ImagePlane.getDefaultPlane())));
        });
        assertEquals(1024,job.predictionLimit);
        assertEquals(1,requests.stream().filter(r->r.getX()==37).count());
        assertTrue(requests.stream().skip(2).allMatch(r->r.getWidth()<=1024));
        assertEquals(requests.size()-1,result.size());
    }

    @Test void failureIsBoundedAndOtherErrorsPropagate(){
        for(String error:List.of("CUDA out of memory","Invalid calibration")){
            int[] calls={0};
            var job=new Job(ignored->{},true);
            assertThrows(IOException.class,()->PredictionTiles.run(job,region(4096,4096,1),2048,true,r->{
                ++calls[0];throw new IOException(error);
            }));
            assertEquals(error.startsWith("CUDA")?3:1,calls[0]);
        }
    }

    @Test void seamOwnershipDoesNotSuppressDistinctNeighbours(){
        var tiles=PredictionTiles.split(region(2700,900,1),2048);
        var merger=new PredictionTiles.Merger(true);
        var plane=ImagePlane.getDefaultPlane();
        int seam=tiles.getFirst().right();
        for(var tile:tiles){
            for(int x:new int[]{seam-24,seam-1,seam+1,seam+25}){
                merger.add(tile,PathObjects.createDetectionObject(ROIs.createRectangleROI(x-8,90,16,16,plane)));
            }
        }
        assertEquals(3,merger.objects().size());
    }
}
