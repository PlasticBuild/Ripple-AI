package com.plasticbuild.ripple.formula;

import ai.onnxruntime.NodeInfo;
import ai.onnxruntime.OnnxJavaType;
import ai.onnxruntime.OnnxTensor;
import ai.onnxruntime.OrtEnvironment;
import ai.onnxruntime.OrtException;
import ai.onnxruntime.OrtSession;
import ai.onnxruntime.TensorInfo;
import java.io.Closeable;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.nio.LongBuffer;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import java.util.function.BooleanSupplier;

/** CPU only. Every Result/tensor/session retires before the caller's shared-local-work gate exits. */
final class OrtFormulaEngine implements AutoCloseable {
    private final OrtEnvironment environment;
    private final OrtSession.SessionOptions options;
    private OrtSession encoder, decoder;
    private final String encoderOutput, decoderOutput;
    private final FormulaTokenizer tokenizer;

    OrtFormulaEngine(FormulaModelStore.PackLease pack,FormulaCancellation cancellation)throws IOException {
        cancellation.check();
        byte[] tokenBytes=Files.readAllBytes(pack.file("tokenizer.json"));
        try{tokenizer=new FormulaTokenizer(tokenBytes);}finally{Arrays.fill(tokenBytes,(byte)0);}
        OrtSession.SessionOptions pendingOptions=null;
        try {
            environment=OrtEnvironment.getEnvironment("Ripple-local-formula");
            environment.setTelemetry(false);
            pendingOptions=new OrtSession.SessionOptions();
            pendingOptions.setExecutionMode(OrtSession.SessionOptions.ExecutionMode.SEQUENTIAL);
            pendingOptions.setIntraOpNumThreads(2);pendingOptions.setInterOpNumThreads(1);
            options=pendingOptions;
        } catch(OrtException | RuntimeException | LinkageError failure){
            if(pendingOptions!=null)pendingOptions.close();
            throw new FormulaFailure(FormulaFailure.Code.RUNTIME,failure);
        }
        try {
            // Session construction has no RunOptions cancellation API. Retain ownership until it returns.
            encoder=environment.createSession(pack.file("encoder_model.onnx").toString(),options);cancellation.check();
            decoder=environment.createSession(pack.file("decoder_model.onnx").toString(),options);cancellation.check();
            require(encoder.getInputNames().equals(Collections.singleton("pixel_values")));
            require(decoder.getInputNames().equals(new java.util.HashSet<>(Arrays.asList("input_ids","encoder_hidden_states"))));
            require(encoder.getOutputNames().size()==1 && decoder.getOutputNames().size()==1);
            encoderOutput=encoder.getOutputNames().iterator().next();decoderOutput=decoder.getOutputNames().iterator().next();
            shape(encoder.getInputInfo().get("pixel_values"),OnnxJavaType.FLOAT,1,3,384,384);
            shape(encoder.getOutputInfo().get(encoderOutput),OnnxJavaType.FLOAT,1,-1,384);
            shape(decoder.getInputInfo().get("input_ids"),OnnxJavaType.INT64,1,-1);
            shape(decoder.getInputInfo().get("encoder_hidden_states"),OnnxJavaType.FLOAT,1,-1,384);
            shape(decoder.getOutputInfo().get(decoderOutput),OnnxJavaType.FLOAT,1,-1,1868);
        } catch(Throwable failure){
            try{close();}catch(Exception cleanup){failure.addSuppressed(cleanup);}
            if(failure instanceof FormulaFailure)throw (FormulaFailure)failure;
            throw new FormulaFailure(FormulaFailure.Code.MODEL_CONTRACT,failure);
        }
    }
    private static void require(boolean value)throws FormulaFailure{if(!value)throw new FormulaFailure(FormulaFailure.Code.MODEL_CONTRACT);}
    private static void shape(NodeInfo node,OnnxJavaType type,long... expected)throws FormulaFailure {
        require(node!=null && node.getInfo() instanceof TensorInfo);
        TensorInfo tensor=(TensorInfo)node.getInfo();long[] dimensions=tensor.getShape();
        require(tensor.type==type && dimensions.length==expected.length);
        for(int i=0;i<dimensions.length;i++){
            if(expected[i]>0)require(dimensions[i]==expected[i]||dimensions[i]==-1);
            else require(dimensions[i]==-1 || dimensions[i]>0 && dimensions[i]<=1024);
        }
    }
    FormulaRecognizer.Result recognize(FloatBuffer pixels,FormulaCancellation cancellation,BooleanSupplier current,FormulaRecognizer.Progress progress)throws IOException {
        Object runLock=new Object();OrtSession.RunOptions[] active=new OrtSession.RunOptions[1];
        long[] generated=new long[FormulaTensor.MAX_TOKENS];
        LongBuffer ids=ByteBuffer.allocateDirect(8*FormulaTensor.MAX_TOKENS).order(ByteOrder.nativeOrder()).asLongBuffer();
        FloatBuffer logits=ByteBuffer.allocateDirect(4*FormulaTensor.MAX_TOKENS*FormulaTensor.VOCABULARY).order(ByteOrder.nativeOrder()).asFloatBuffer();
        try(OrtSession.RunOptions run=new OrtSession.RunOptions()){
            synchronized(runLock){active[0]=run;}
            try(Closeable registered=cancellation.onCancel(()->{
                synchronized(runLock){if(active[0]!=null)try{active[0].setTerminate(true);}catch(OrtException ignored){/* Run completion still owns retirement. */}}
            })){
                check(cancellation,current);progress.phase(FormulaRecognizer.Phase.ENCODING);
                try(OnnxTensor input=OnnxTensor.createTensor(environment,pixels,new long[]{1,3,384,384});
                    OrtSession.Result encoded=encoder.run(Collections.singletonMap("pixel_values",input),run)){
                    check(cancellation,current);
                    Object value=encoded.get(encoderOutput).orElseThrow(()->new IllegalStateException("Encoder output missing"));
                    require(value instanceof OnnxTensor);OnnxTensor hidden=(OnnxTensor)value;
                    TensorInfo hiddenInfo=hidden.getInfo();long[] h=hiddenInfo.getShape();
                    require(hiddenInfo.type==OnnxJavaType.FLOAT&&h.length==3&&h[0]==1&&h[1]>=1&&h[1]<=1024&&h[2]==384);
                    ids.put(0,1L);int count=0;progress.phase(FormulaRecognizer.Phase.DECODING);
                    for(int step=0;step<FormulaTensor.MAX_TOKENS;step++){
                        check(cancellation,current);int positions=step+1;
                        LongBuffer prefix=ids.duplicate();prefix.position(0);prefix.limit(positions);
                        FloatBuffer scores=logits.duplicate();scores.position(0);scores.limit(positions*FormulaTensor.VOCABULARY);
                        try(OnnxTensor tokenInput=OnnxTensor.createTensor(environment,prefix.slice(),new long[]{1,positions});
                            OnnxTensor scoreOutput=OnnxTensor.createTensor(environment,scores.slice(),new long[]{1,positions,FormulaTensor.VOCABULARY})){
                            Map<String,OnnxTensor> inputs=new HashMap<>();inputs.put("input_ids",tokenInput);inputs.put("encoder_hidden_states",hidden);
                            // ORT writes into caller-owned direct logits. No whole-tensor getFloatBuffer copy.
                            try(OrtSession.Result result=decoder.run(inputs,Collections.emptySet(),Collections.singletonMap(decoderOutput,scoreOutput),run)){
                                check(cancellation,current);
                                int next=FormulaTensor.lastArgmax(scores,positions);
                                if(next==2){
                                    String latex=tokenizer.decode(generated,count);
                                    if(latex.trim().isEmpty())throw new FormulaFailure(FormulaFailure.Code.EMPTY_RESULT);
                                    check(cancellation,current);return new FormulaRecognizer.Result(latex,count);
                                }
                                generated[count++]=next;progress.tokens(count);
                                if(positions<FormulaTensor.MAX_TOKENS)ids.put(positions,next);
                            }
                        }
                    }
                    throw new FormulaFailure(FormulaFailure.Code.TOKEN_LIMIT);
                }
            } finally {synchronized(runLock){active[0]=null;}}
        } catch(FormulaFailure failure){throw failure;}
        catch(OrtException | RuntimeException | LinkageError failure){cancellation.check();throw new FormulaFailure(FormulaFailure.Code.RUNTIME,failure);}
        finally{Arrays.fill(generated,0L);for(int i=0;i<ids.capacity();i++)ids.put(i,0L);FormulaTensor.wipe(logits);}
    }
    static void check(FormulaCancellation cancellation,BooleanSupplier current)throws FormulaFailure {
        cancellation.check();if(!current.getAsBoolean())throw new FormulaFailure(FormulaFailure.Code.STALE_OWNER);
    }
    @Override public void close()throws IOException {
        Exception failure=null;
        if(decoder!=null)try{decoder.close();}catch(Exception e){failure=e;}finally{decoder=null;}
        if(encoder!=null)try{encoder.close();}catch(Exception e){if(failure==null)failure=e;else failure.addSuppressed(e);}finally{encoder=null;}
        try{options.close();}catch(Exception e){if(failure==null)failure=e;else failure.addSuppressed(e);}
        // OrtEnvironment is the process singleton, not owned by this recognizer.
        if(failure!=null)throw new FormulaFailure(FormulaFailure.Code.RUNTIME,failure);
    }
}
