// Windows PowerShell 5.1 Add-Type helper for U2-Netp's 320x320 NCHW input.
using System;
using System.Collections.Generic;
using System.Drawing;
using System.Drawing.Drawing2D;
using System.Drawing.Imaging;
using System.IO;
using System.Runtime.InteropServices;

namespace Shijing {
    public static class MaskPixels {
        const int Edge = 320;
        const int Plane = Edge * Edge;
        const PixelFormat Bgr = PixelFormat.Format24bppRgb;

        // Suppress small detached detections such as table markers. Retain larger
        // disconnected pieces and never apply this to user-corrected masks.
        static void RemoveSpecks(byte[] pixels) {
            var labels=new int[Plane];
            var queue=new int[Plane];
            var sizes=new List<int>{0};
            int largest=0;
            for(int index=0;index<Plane;index++) {
                if(labels[index]!=0 || pixels[3*index]<128) continue;
                int id=sizes.Count, tail=1;
                queue[0]=index;
                labels[index]=id;
                for(int head=0;head<tail;head++) {
                    int x=queue[head]%Edge, y=queue[head]/Edge;
                    for(int v=Math.Max(0,y-1); v<=Math.Min(Edge-1,y+1);v++)
                    for(int u=Math.Max(0,x-1); u<=Math.Min(Edge-1,x+1);u++) {
                        int n=v*Edge+u;
                        if(labels[n]!=0 || pixels[3*n]<128) continue;
                        labels[n]=id;
                        queue[tail++]=n;
                    }
                }
                sizes.Add(tail);
                largest=Math.Max(largest,tail);
            }
            for(int i=0;i<Plane;i++) {
                if(labels[i]!=0 && sizes[labels[i]]<.12*largest)
                    pixels[3*i]=pixels[3*i+1]=pixels[3*i+2]=0;
            }
        }

        static Bitmap Scale(Image image, int width, int height) {
            var output = new Bitmap(width, height, Bgr);
            using (var g=Graphics.FromImage(output))
            using (var attr=new ImageAttributes()) {
                attr.SetWrapMode(WrapMode.TileFlipXY);
                g.InterpolationMode=InterpolationMode.HighQualityBicubic;
                g.PixelOffsetMode=PixelOffsetMode.Half;
                g.DrawImage(image, new Rectangle(0,0,width,height), 0,0,image.Width,image.Height,GraphicsUnit.Pixel,attr);
            }
            return output;
        }

        public static float[] Input(string source) {
            using(var image=Image.FromFile(source))
            using(var small=Scale(image,Edge,Edge)) {
                var bytes=new byte[Plane*3];
                var data=small.LockBits(new Rectangle(0,0,Edge,Edge),ImageLockMode.ReadOnly,Bgr);
                try { Marshal.Copy(data.Scan0,bytes,0,bytes.Length); }
                finally { small.UnlockBits(data); }
                float max=1;
                foreach(byte value in bytes) if(value>max) max=value;
                var input=new float[Plane*3];
                for(int p=0;p<Plane;p++) {
                    input[p]         = (bytes[3*p+2]/max-.485f)/.229f;
                    input[Plane+p]   = (bytes[3*p+1]/max-.456f)/.224f;
                    input[2*Plane+p] = (bytes[3*p]/max-.406f)/.225f;
                }
                return input;
            }
        }

        // One-cell margin at 320 x 320 protects the silhouette during the
        // cross-view check. It does not change the user's full-size mask.
        public static byte[] SupportMap(string filename) {
            using (var image=Image.FromFile(filename))
            using (var small=Scale(image,Edge,Edge)) {
                var bytes=new byte[Plane*3];
                var data=small.LockBits(new Rectangle(0,0,Edge,Edge),ImageLockMode.ReadOnly,Bgr);
                try { Marshal.Copy(data.Scan0,bytes,0,bytes.Length); }
                finally { small.UnlockBits(data); }
                var map=new byte[Plane];
                for(int i=0;i<Plane;i++) {
                    if(bytes[i*3]<96) continue;
                    int x=i%Edge,y=i/Edge;
                    for(int v=Math.Max(0,y-1);v<=Math.Min(Edge-1,y+1);v++)
                    for(int u=Math.Max(0,x-1);u<=Math.Min(Edge-1,x+1);u++)
                        map[v*Edge+u]=1;
                }
                return map;
            }
        }

        static double Write(Bitmap image, string dest, bool automatic) {
            int width=image.Width, height=image.Height;
            var data=image.LockBits(new Rectangle(0,0,width,height), ImageLockMode.ReadWrite, Bgr);
            long count=0;
            try {
                var bytes=new byte[width*3];
                for(int y=0;y<height;y++) {
                    IntPtr row=IntPtr.Add(data.Scan0,y*data.Stride);
                    Marshal.Copy(row,bytes,0,bytes.Length);
                    for(int i=0;i<width*3;i+=3) {
                        byte v=(byte)(bytes[i]+bytes[i+1]+bytes[i+2]>=384?255:0);
                        if (v!=0) count++;
                        bytes[i]=bytes[i+1]=bytes[i+2]=v;
                    }
                    Marshal.Copy(bytes,0,row,bytes.Length);
                }
            } finally { image.UnlockBits(data); }
            double area=(double)count/(width*height);
            if(area<=0 || area>=1 || (automatic && (area<.01 || area>.98)))
                throw new InvalidDataException("Unexpected mask area for "+Path.GetFileName(dest));
            image.Save(dest,ImageFormat.Png);
            return area;
        }

        public static double Predicted(string source, string dest, object output) {
            var values=new List<float>((IEnumerable<float>)output);
            if(values.Count!=Plane) throw new InvalidDataException("Invalid U2-Netp output shape");
            float min=1, max=0;
            foreach(float v in values) {
                if(float.IsNaN(v) || float.IsInfinity(v)) throw new InvalidDataException("Invalid confidence");
                min=Math.Min(min,v); max=Math.Max(max,v);
            }
            if(max-min<.2f || max<.45f) throw new InvalidDataException("Low foreground confidence");
            var bytes=new byte[Plane*3];
            for(int p=0;p<Plane;p++) {
                byte v=(byte)Math.Round(255*(values[p]-min)/(max-min));
                bytes[3*p]=bytes[3*p+1]=bytes[3*p+2]=v;
            }
            RemoveSpecks(bytes);
            using(var map=new Bitmap(Edge,Edge,Bgr))
            using(var image=Image.FromFile(source)) {
                var data=map.LockBits(new Rectangle(0,0,Edge,Edge),ImageLockMode.WriteOnly,Bgr);
                try { Marshal.Copy(bytes,0,data.Scan0,bytes.Length); }
                finally { map.UnlockBits(data); }
                using(var resized=Scale(map,image.Width,image.Height))
                    return Write(resized,dest,true);
            }
        }

        public static double Corrected(string source, string dest, string correction) {
            using(var image=Image.FromFile(source))
            using(var mask=Image.FromFile(correction)) {
                if(mask.RawFormat.Guid!=ImageFormat.Png.Guid || mask.Width!=image.Width || mask.Height!=image.Height)
                    throw new InvalidDataException("Expected a same-size PNG: "+Path.GetFileName(correction));
                using(var rgb=Scale(mask,image.Width,image.Height))
                    return Write(rgb,dest,false);
            }
        }
    }
}
