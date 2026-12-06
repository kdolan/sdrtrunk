/*
 * ******************************************************************************
 * sdrtrunk
 * Copyright (C) 2014-2018 Dennis Sheirer
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program.  If not, see <http://www.gnu.org/licenses/>
 * *****************************************************************************
 */
package io.github.dsheirer.module.decode.mdc1200;

import io.github.dsheirer.bits.MessageFramer;
import io.github.dsheirer.bits.SyncPattern;
import io.github.dsheirer.dsp.NRZDecoder;
import io.github.dsheirer.dsp.afsk.AFSK1200Decoder;
import io.github.dsheirer.message.IMessage;
import io.github.dsheirer.module.decode.DecoderType;
import io.github.dsheirer.module.decode.afsk.AbstractAFSKDecoder;
import io.github.dsheirer.sample.Listener;
import java.util.HashMap;
import java.util.Map;

/**
 * MDC1200 Decoder - 1200 baud 2FSK decoder.
 *
 * Uses dual-branch diversity demodulation: the same FM-demodulated audio is decoded in parallel by
 * two independent AFSK branches - branch A with the original real (phase-sensitive) correlator and
 * branch B with a phase-invariant quadrature correlator. The two branches lock timing and slice
 * bits differently, so they recover complementary sets of marginal bursts; any CRC-valid decode
 * from either branch is emitted (with short-window de-duplication so a burst caught by both is only
 * reported once). Because every emitted decode is CRC-validated, combining branches raises the
 * detection rate without adding false positives.
 */
public class MDCDecoder extends AbstractAFSKDecoder
{
    private static final int MESSAGE_LENGTH = 304;

    //Allowed bit errors in the 40-bit preamble for soft sync matching. Soft matching is safe
    //because MDC1200FEC runs convolutional forward-error-correction + CRC-16-CCITT over each
    //framed message; noise matches that happen to satisfy soft sync will fail the CRC and be
    //rejected by MDCDecoderState.receive(). Default 8 is ~20% BER tolerance on the preamble,
    //roughly matching what marginal real signals exhibit. Configurable via the MDC-1200 user
    //preference (Mdc1200Preference), or -Dmdc.sync.threshold=N for field experimentation.
    private static final int DEFAULT_SYNC_BIT_ERROR_THRESHOLD =
        Integer.getInteger("mdc.sync.threshold", 8);

    //De-duplication window (8 kHz samples, ~0.5s) that collapses the same burst decoded by both
    //branches. Real re-keys of the same unit are far longer than this, so distinct bursts survive.
    private static final long DEDUP_WINDOW_SAMPLES = 4000;

    private final int mSyncBitErrorThreshold;
    private boolean mPreSquelchFeed;
    private java.util.function.BooleanSupplier mAcceptGate;

    //Branch A (real correlator): the base AbstractAFSKDecoder chain.
    private NRZDecoder mNRZDecoder;
    private MessageFramer mMessageFramer;
    private MDCMessageProcessor mMessageProcessor;

    //Branch B (quadrature correlator): an independent chain over the same audio.
    private AFSK1200Decoder mQuadratureDecoder;
    private NRZDecoder mQuadratureNRZDecoder;
    private MessageFramer mQuadratureFramer;
    private MDCMessageProcessor mQuadratureProcessor;

    //Recently emitted (unit:opcode:bot) -> sample offset, for cross-branch de-duplication.
    //Bounded by the number of distinct unit/opcode combinations seen (tiny in practice).
    private final Map<String,Long> mRecentDecodes = new HashMap<>();

    //Timing-phase diversity: extra real + quadrature branches fed the same audio delayed by a few 8 kHz samples, so that
    //each burst is sliced on several sample grids.  The AFSK demodulator makes a hard decision per sample at 6 samples
    //per bit and recovers timing from those decisions, so whether a burst decodes depends on where its first bits land
    //on the grid.  Seacoast NET captures 12-06 (39 files, 93 two-tone bursts): 73 decoded with the two undelayed
    //branches, 92 with delays 1-7, no new unit IDs, 0 false decodes in 2 h of noise; ~1.75% of a core per channel
    //while the squelch is open.  Override with -Dmdc.phase.delays=a,b,... (8 kHz samples; 0 disables).
    private static final int[] PHASE_DELAYS = parseDelays(System.getProperty("mdc.phase.delays", "1,2,3,4,5,6,7"));
    private final java.util.List<PhaseBranch> mPhaseBranches = new java.util.ArrayList<>();
    private long mSampleCounter;

    public MDCDecoder()
    {
        this(DEFAULT_SYNC_BIT_ERROR_THRESHOLD);
    }

    public MDCDecoder(int syncBitErrorThreshold)
    {
        super(AFSK1200Decoder.Output.INVERTED);
        mSyncBitErrorThreshold = syncBitErrorThreshold;
        init();
    }

    protected MDCDecoder(AFSK1200Decoder decoder)
    {
        super(decoder);
        mSyncBitErrorThreshold = DEFAULT_SYNC_BIT_ERROR_THRESHOLD;
        init();
    }

    private void init()
    {
        //Branch A - real correlator (the base decoder from AbstractAFSKDecoder).
        mNRZDecoder = new NRZDecoder(NRZDecoder.MODE_INVERTED);
        getDecoder().setSymbolProcessor(mNRZDecoder);
        mMessageFramer = new MessageFramer(SyncPattern.MDC1200.getPattern(), MESSAGE_LENGTH,
            mSyncBitErrorThreshold);
        mNRZDecoder.setListener(mMessageFramer);
        mMessageProcessor = new MDCMessageProcessor();
        mMessageFramer.addMessageListener(mMessageProcessor);
        //Branch A forwards CRC-valid decodes (de-duplicated) and also its CRC-fail messages (for
        //diagnostics/logging); branch B forwards only its CRC-valid decodes.
        //With a pre-squelch feed the decoder runs on the noise between transmissions, so CRC-fail messages are noise.
        mMessageProcessor.addMessageListener(message -> forward(message, !mPreSquelchFeed));

        //Branch B - quadrature correlator, independent AFSK chain over the same audio.
        mQuadratureDecoder = new AFSK1200Decoder(AFSK1200Decoder.Output.INVERTED, true);
        mQuadratureNRZDecoder = new NRZDecoder(NRZDecoder.MODE_INVERTED);
        mQuadratureDecoder.setSymbolProcessor(mQuadratureNRZDecoder);
        mQuadratureFramer = new MessageFramer(SyncPattern.MDC1200.getPattern(), MESSAGE_LENGTH,
            mSyncBitErrorThreshold);
        mQuadratureNRZDecoder.setListener(mQuadratureFramer);
        mQuadratureProcessor = new MDCMessageProcessor();
        mQuadratureFramer.addMessageListener(mQuadratureProcessor);
        mQuadratureProcessor.addMessageListener(message -> forward(message, false));

        for(int delay: PHASE_DELAYS)
        {
            mPhaseBranches.add(new PhaseBranch(delay, false));
            mPhaseBranches.add(new PhaseBranch(delay, true));
        }
    }

    /**
     * Switches this decoder to a pre-squelch feed: the processing chain's (squelch gated) demodulated audio is ignored
     * and the source calls receivePreSquelch() with continuous audio instead.
     */
    public void setPreSquelchFeed(boolean preSquelchFeed, java.util.function.BooleanSupplier acceptGate)
    {
        mPreSquelchFeed = preSquelchFeed;
        mAcceptGate = acceptGate;
    }

    /**
     * Continuous (pre-squelch) demodulated audio at 8 kHz.
     */
    public void receivePreSquelch(float[] realBuffer)
    {
        decode(realBuffer);
    }

    @Override
    public void receive(float[] realBuffer)
    {
        if(!mPreSquelchFeed)
        {
            decode(realBuffer);
        }
    }

    private void decode(float[] realBuffer)
    {
        mSampleCounter += realBuffer.length;
        super.receive(realBuffer);              //branch A
        mQuadratureDecoder.receive(realBuffer); //branch B

        for(PhaseBranch branch: mPhaseBranches)
        {
            branch.receive(realBuffer);
        }
    }

    /**
     * Diversity collector. Forwards a CRC-valid MDC decode from either branch, suppressing an
     * identical decode seen within the de-duplication window (the same burst caught by both
     * branches). CRC-fail messages are forwarded only from branch A to preserve existing
     * diagnostic behavior without doubling.
     *
     * @param message decoded message
     * @param forwardInvalid true for branch A (forward CRC-fail messages too), false for branch B
     */
    private static int[] parseDelays(String value)
    {
        if(value == null || value.isBlank())
        {
            return new int[0];
        }

        return java.util.Arrays.stream(value.split(",")).map(String::trim).filter(v -> !v.isEmpty())
            .mapToInt(Integer::parseInt).filter(d -> d > 0).toArray();
    }

    /**
     * An extra AFSK demodulator, NRZ decoder, framer and message processor fed the audio delayed by a fixed number of
     * samples.  Forwards only CRC-valid messages (de-duplicated with the other branches).
     */
    private class PhaseBranch
    {
        private final AFSK1200Decoder mDecoder;
        private float[] mDelayLine;

        PhaseBranch(int delay, boolean quadrature)
        {
            mDelayLine = new float[delay];
            mDecoder = new AFSK1200Decoder(AFSK1200Decoder.Output.INVERTED, quadrature);
            NRZDecoder nrz = new NRZDecoder(NRZDecoder.MODE_INVERTED);
            mDecoder.setSymbolProcessor(nrz);
            MessageFramer framer = new MessageFramer(SyncPattern.MDC1200.getPattern(), MESSAGE_LENGTH,
                mSyncBitErrorThreshold);
            nrz.setListener(framer);
            MDCMessageProcessor processor = new MDCMessageProcessor();
            framer.addMessageListener(processor);
            processor.addMessageListener(message -> forward(message, false));
        }

        void receive(float[] buffer)
        {
            int delay = mDelayLine.length;
            float[] combined = new float[delay + buffer.length];
            System.arraycopy(mDelayLine, 0, combined, 0, delay);
            System.arraycopy(buffer, 0, combined, delay, buffer.length);
            mDecoder.receive(java.util.Arrays.copyOf(combined, buffer.length));
            mDelayLine = java.util.Arrays.copyOfRange(combined, buffer.length, combined.length);
        }
    }

    private void forward(IMessage message, boolean forwardInvalid)
    {
        if(message instanceof MDCMessage mdc)
        {
            if(mdc.isValid())
            {
                //Pre-squelch feed: accept only while the channel's squelch is open (or just closed), not from the noise
                //between transmissions
                if(mAcceptGate != null && !mAcceptGate.getAsBoolean())
                {
                    return;
                }

                String key = mdc.getFromIdentifier().getValue() + ":" + mdc.getOpcode() + ":" + mdc.isBOT();
                Long last = mRecentDecodes.get(key);

                if(last != null && (mSampleCounter - last) < DEDUP_WINDOW_SAMPLES)
                {
                    return; //duplicate of a burst already emitted by the other branch
                }

                mRecentDecodes.put(key, mSampleCounter);
            }
            else if(!forwardInvalid)
            {
                return;
            }
        }

        Listener<IMessage> listener = getMessageListener();

        if(listener != null)
        {
            listener.receive(message);
        }
    }

    @Override
    public DecoderType getDecoderType()
    {
        return DecoderType.MDC1200;
    }

    public MessageFramer getMessageFramer()
    {
        return mMessageFramer;
    }

    /**
     * Package-visible for test instrumentation: allows a replay test to install a diagnostic tap
     * on the decoded bit stream before it reaches the framer.
     */
    NRZDecoder getNRZDecoder()
    {
        return mNRZDecoder;
    }
}
