"""Compile the activity launch methods against a deterministic clock and service."""
import re
import subprocess
import tempfile
import unittest
from pathlib import Path


MANAGERS = (Path(__file__).resolve().parents[2] /
            "Bcore/src/main/java/top/niunaijun/blackbox/fake/frameworks")
STUBS = """
class Dispatch {
    static int clock, launches, reads, ready = BACKOFF;
    static boolean main,fail,stop;
    static final long RETRY_TIMEOUT_MS=BACKOFF;
    static final String TAG="test";
    static class Intent{}
    static class RemoteException extends Exception{}
    static class DeadObjectException extends RemoteException {}
    static class Slog {static void e(String t,String s,Throwable...x){}static void w(String t,String s,Throwable...x){}}
    static class Thread {
        static boolean interrupted=false;
        static void sleep(long n)throws InterruptedException{if(stop)throw new InterruptedException();clock+=n;}
        static Thread currentThread(){return new Thread();}
        void interrupt(){interrupted=true;}
        boolean isInterrupted(){return interrupted;}
    }
    static class Looper {static int myLooper(){return main?1:0;}static int getMainLooper(){return 1;}}
    static class IBActivityManagerService {
        void startActivity(Intent i,int id)throws RemoteException {
            assert id==7;launches++; if(fail)throw new DeadObjectException();
        }
    }
    static IBActivityManagerService getService(){reads++;return clock>=ready?new IBActivityManagerService():null;}
    static void clearServiceCache(){}
"""
CHECKS = """
    public static void main(String[] args){
        var c=new Dispatch();var x=new Intent();
        c.startActivity(x,7);
        System.out.println("reconnect time="+clock+" reads="+reads+" requests="+launches);
        assert launches==1;
        ready=clock=reads=launches=0;
        assert c.tryStartActivity(x,7) && clock==0 && reads==1 && launches==1;
        fail=true; launches=0;
        assert !c.tryStartActivity(x,7) && launches==1;
        fail=false; ready=10000; reads=launches=0;
        assert !c.tryStartActivity(x,7) && clock==BACKOFF && reads==2 && launches==0;
        main=true; clock=reads=0;
        assert !c.tryStartActivity(x,7) && clock==0 && launches==0 && reads==1;
        main=false; stop=true;
        assert !c.tryStartActivity(x,7) && clock==0 && launches==0 && Thread.interrupted;
        System.out.println("PASS warm, cold, disconnected, lost reply, main thread, interruption");
    }
}
"""


class ActivityDispatch(unittest.TestCase):
    def test_reconnect_before_dispatch_only(self):
        base = (MANAGERS / "BlackManager.java").read_text()
        delay = re.search(r"RETRY_TIMEOUT_MS\s*=\s*(\d+)", base)[1]
        source = (MANAGERS / "BActivityManager.java").read_text()
        methods = source[source.index("    public void startActivity(Intent"):
                         source.index("    public int startActivityAms")]
        code = STUBS.replace("BACKOFF", delay) + methods + CHECKS.replace("BACKOFF", delay)
        with tempfile.TemporaryDirectory() as tmp:
            java = Path(tmp) / "Dispatch.java"
            java.write_text(code)
            subprocess.run(["java", "-ea", java], check=True, timeout=30)
