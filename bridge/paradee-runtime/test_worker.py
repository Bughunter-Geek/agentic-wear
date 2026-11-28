import io
import json
import unittest
from unittest.mock import patch
import worker

class WorkerTest(unittest.TestCase):
    def run_requests(self, requests):
        source=io.BytesIO(b''.join((json.dumps(dict(request=i+1,**r))+'\n').encode() for i,r in enumerate(requests)))
        sink=io.BytesIO()
        with patch.object(worker,'pcm_chunks',lambda m,t,v: (x for x in [t.encode()*2,b'zz'])):
            worker.serve(None,'af_heart',source,sink)
        return [json.loads(x) for x in sink.getvalue().splitlines()]
    def test_old_stop_cannot_cancel_replacement(self):
        rows=self.run_requests([{'op':'start','token':'a','text':'a'},{'op':'start','token':'b','text':'b'},
          {'op':'stop','token':'a'},{'op':'next','token':'b'},{'op':'next','token':'b'}])
        self.assertEqual(rows[1]['pcm'],'YmI=');self.assertEqual(rows[3]['pcm'],'eno=');self.assertTrue(rows[4]['done'])
    def test_stop_releases_generator(self):
        rows=self.run_requests([{'op':'start','token':'a','text':'a'},{'op':'stop','token':'a'},{'op':'next','token':'a'},{'op':'ping'}])
        self.assertIn('error',rows[2]);self.assertTrue(rows[3]['ready'])
    def test_rejects_input_and_keeps_worker_reusable(self):
        for text in ['', 'x'*12001, 1]:
            rows=self.run_requests([{'op':'start','token':'a','text':text},{'op':'ping'}])
            self.assertIn('error',rows[0]);self.assertTrue(rows[1]['ready'])
    def test_no_eager_generation_after_first_frame(self):
        steps=[]
        def generate(*args):
            steps.append(1);yield b'aa';steps.append(2);yield b'bb'
        with patch.object(worker,'pcm_chunks',generate):
            worker.serve(None,'af_heart',io.BytesIO(b'{"request":1,"op":"start","token":"a","text":"a"}\n'),io.BytesIO())
        self.assertEqual(steps,[1])
if __name__=='__main__':unittest.main()
