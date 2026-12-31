// PowerShell 5.1 Add-Type helper. Reads the OPENCV model requested by run.ps1.
// COLMAP binary format: https://colmap.github.io/format.html
using System;
using System.Collections.Generic;
using System.IO;
using System.Text;

namespace Shijing {
    public sealed class Camera {
        public string name;
        public int width, height;
        public double fx, fy, cx, cy;
        public double[] distortion, position, forward, up, target;
        public int target_track;
        public double? target_error_px;
        internal double[] right;
        internal double nearest;

        internal void Pose(BinaryReader b) {
            double w=b.ReadDouble(), x=b.ReadDouble(), y=b.ReadDouble(), z=b.ReadDouble();
            double a=b.ReadDouble(), h=b.ReadDouble(), c=b.ReadDouble();
            // COLMAP stores world-to-camera as R(q) p + t. Rows are right, down, forward.
            right = new double[]{1-2*(y*y+z*z), 2*(x*y-z*w), 2*(x*z+y*w)};
            up = new double[]{-2*(x*y+z*w), 2*(x*x+z*z)-1, -2*(y*z-x*w)};
            forward = new double[]{2*(x*z-y*w), 2*(y*z+x*w), 1-2*(x*x+y*y)};
            position = new double[3];
            for (int i=0;i<3;i++) position[i] = -right[i]*a + up[i]*h - forward[i]*c;
        }

        internal void Consider(double[] p, int views, double error) {
            double a=0, h=0, c=0;
            for (int i=0;i<3;i++) {
                double d = p[i]-position[i];
                a+=d*right[i]; h-=d*up[i]; c+=d*forward[i];
            }
            if (c<=0) return;
            double x=a/c, y=h/c, r2=x*x+y*y;
            double k=1+distortion[0]*r2+distortion[1]*r2*r2;
            double u=cx+fx*(k*x+2*distortion[2]*x*y+distortion[3]*(r2+2*x*x));
            double v=cy+fy*(k*y+distortion[2]*(r2+2*y*y)+2*distortion[3]*x*y);
            double dx=u-width*0.5, dy=v-height*0.5, distance2=dx*dx+dy*dy;
            if (distance2<nearest) {
                nearest=distance2;
                target=(double[])p.Clone();
                target_track=views;
                target_error_px=error;
            }
        }

        static double[] Transform(double[] p, double[] m, bool direction) {
            var v = new double[3];
            for(int i=0;i<3;i++)
                v[i] = m[i*4]*p[0] + m[i*4+1]*p[1] + m[i*4+2]*p[2] + (direction ? 0 : m[i*4+3]);
            double f = direction ? 1.0 / Math.Sqrt(v[0]*v[0]+v[1]*v[1]+v[2]*v[2]) : 1.0;
            // Match the raw PLY/SOG file coordinates written by Spirula --y-up 1.
            return new double[]{-f*v[0], -f*v[2], -f*v[1]};
        }

        internal void ToFileFrame(double[] matrix) {
            position=Transform(position, matrix, false);
            forward=Transform(forward, matrix, true);
            up=Transform(up, matrix, true);
            if (target!=null) target=Transform(target, matrix, false);
        }
    }

    public sealed class Colmap {
        public int points;
        public double meanError;
        public List<Camera> cameras = new List<Camera>();
        public void ToFileFrame(double[] matrix) {
            if (matrix.Length!=16) throw new InvalidDataException("Bad train_from_world");
            foreach(var camera in cameras) camera.ToFileFrame(matrix);
        }

        static BinaryReader Open(string path, string file) {
            return new BinaryReader(new BufferedStream(File.OpenRead(Path.Combine(path,file)), 65536));
        }

        public static Colmap Read(string path) {
            var model = new Colmap();
            var lenses = new Dictionary<int,Camera>();
            using (var b=Open(path,"cameras.bin")) {
                int count=checked((int)b.ReadUInt64());
                for(int i=0;i<count;i++) {
                    int id=b.ReadInt32();
                    if (b.ReadInt32()!=4) throw new InvalidDataException("Expected OPENCV intrinsics");
                    var l = new Camera();
                    l.width=checked((int)b.ReadUInt64()); l.height=checked((int)b.ReadUInt64());
                    l.fx=b.ReadDouble(); l.fy=b.ReadDouble(); l.cx=b.ReadDouble(); l.cy=b.ReadDouble();
                    l.distortion=new double[]{b.ReadDouble(),b.ReadDouble(),b.ReadDouble(),b.ReadDouble()};
                    lenses.Add(id,l);
                }
            }
            var byId = new Dictionary<int,Camera>();
            using (var b=Open(path,"images.bin")) {
                int count=checked((int)b.ReadUInt64());
                for (int i=0;i<count;i++) {
                    int id=b.ReadInt32();
                    var view=new Camera();
                    view.Pose(b);
                    var lens=lenses[b.ReadInt32()];
                    view.width=lens.width; view.height=lens.height;
                    view.fx=lens.fx; view.fy=lens.fy; view.cx=lens.cx; view.cy=lens.cy;
                    view.distortion=lens.distortion;
                    view.nearest=Math.Pow(0.15*Math.Min(view.width,view.height),2);
                    var name=new List<byte>();
                    byte next;
                    while((next=b.ReadByte())!=0) name.Add(next);
                    view.name=Encoding.UTF8.GetString(name.ToArray());
                    byId.Add(id,view);
                    model.cameras.Add(view);
                    long size=checked((long)b.ReadUInt64()*24);
                    if (size>b.BaseStream.Length-b.BaseStream.Position) throw new EndOfStreamException();
                    b.BaseStream.Seek(size,SeekOrigin.Current);
                }
            }
            // Use only observed points with support in at least three views.
            long observations=0;
            using (var b=Open(path,"points3D.bin")) {
                model.points=checked((int)b.ReadUInt64());
                var point=new double[3];
                for(int i=0;i<model.points;i++) {
                    b.ReadUInt64();
                    for(int j=0;j<3;j++) point[j]=b.ReadDouble();
                    b.ReadByte(); b.ReadByte(); b.ReadByte();
                    double error=b.ReadDouble();
                    int n=checked((int)b.ReadUInt64());
                    observations+=n;
                    model.meanError+=n*error;
                    for(int j=0;j<n;j++) {
                        var view=byId[b.ReadInt32()];
                        b.ReadInt32();
                        if(n>=3 && error>=0 && error<=1) view.Consider(point,n,error);
                    }
                }
            }
            if (observations==0) throw new InvalidDataException("No sparse observations");
            model.meanError/=observations;
            return model;
        }
    }
}
