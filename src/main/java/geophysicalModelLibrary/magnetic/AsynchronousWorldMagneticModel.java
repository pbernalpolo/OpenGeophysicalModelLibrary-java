package geophysicalModelLibrary.magnetic;


import java.util.concurrent.locks.LockSupport;

import numericalLibrary.types.Vector3;



/**
 * Takes the evaluation time out of {@link WorldMagneticModel#setPosition(Vector3)}.
 * <p>
 * Offers the same methods as the decorated model, and answers with the same magnetic field.
 * What changes is when the work happens;
 * {@link #setPosition(Vector3)} hands the point to a thread of its own and returns.
 * {@link #getMagneticField()} answers from the last evaluation that finished.
 * <p>
 * Evaluating a spherical harmonic expansion takes time, even at the low degree of a world magnetic model.
 * A caller that cannot spare that on a single call can use this class to parallelize computations.
 * What it gets instead is a field belonging to a point slightly behind the last one set.
 * <p>
 * That trade is acceptable because of what the field is like.
 * It is static in the Earth-fixed frame, and it is smooth.
 * A field computed a short distance back is therefore very nearly the one at the current point.
 * <p>
 * How far behind is set by {@link #setMinimumDistanceBetweenEvaluations(double)}.
 * A point is evaluated only once it has moved more than that from the one the stored field belongs to.
 * The larger the distance, the fewer evaluations happen, and the further behind the answer sits.
 * Near zero, the thread evaluates without pause, and occupies a core permanently.
 * <p>
 * The method {@link #setPosition(Vector3)} only evaluates before returning in 2 scenarios:
 * - After {@link #start()}: until it has run there is nothing for {@link #getMagneticField()} to answer with.
 *   That first call therefore behaves exactly like the decorated model's, as does the getter that follows it.
 *   Before it, {@link #getMagneticField()} throws {@link IllegalStateException}.
 * - On a jump: a point further than {@link #setMaximumDistanceBetweenEvaluations(double)}
 *   from the one the stored field belongs to.
 *   Answering it from the stored field would hand out the evaluation of a distant point.
 * <p>
 * This model is meant to follow a single point that moves continuously, so a jump means it is being used otherwise.
 * For instance, callers at distant locations may be sharing one instance, when each should have its own.
 * Every jump therefore prints a warning, besides being evaluated.
 * <p>
 * Requests do not accumulate.
 * The point awaiting evaluation is a single slot, and a newer point overwrites it.
 * The point most recently set is always the one that ends up evaluated.
 * <p>
 * The decorated model is driven only from here.
 * It must not be used anywhere else once it has been handed over.
 * Its epoch-dependent coefficients are reached through {@link #setDecimalYear(double)}, which this model only accepts
 * while stopped, since changing them under a running evaluation would corrupt it.
 * <p>
 * The evaluating thread is under the caller's control.
 * {@link #start()} creates it, and {@link #stop()} ends it and waits for it to finish.
 * A model that is not started refuses positions.
 * A stopped model can be started again.
 * <p>
 * This decorator may be used from several threads at once.
 */
public final class AsynchronousWorldMagneticModel
	implements MagneticFieldModel
{
	////////////////////////////////////////////////////////////////
	/// PRIVATE CONSTANTS
	////////////////////////////////////////////////////////////////

	/**
	 * Distance a point may move before the decorated model is evaluated again [m].
	 * Used until {@link #setMinimumDistanceBetweenEvaluations(double)} says otherwise.
	 * <p>
	 * It is chosen so that the field is not visibly affected.
	 * See {@link #setMinimumDistanceBetweenEvaluations(double)} for what other distances cost.
	 */
	private static final double DEFAULT_MINIMUM_DISTANCE_BETWEEN_EVALUATIONS = 100.0;  // [m]

	/**
	 * Distance from the last evaluated point beyond which a point is a jump, evaluated before returning [m].
	 * Used until {@link #setMaximumDistanceBetweenEvaluations(double)} says otherwise.
	 * <p>
	 * It is far more than a vehicle moves while one evaluation runs, so that only a jump reaches it.
	 */
	private static final double DEFAULT_MAXIMUM_DISTANCE_BETWEEN_EVALUATIONS = 10000.0;  // [m]



	////////////////////////////////////////////////////////////////
	/// PRIVATE VARIABLES
	////////////////////////////////////////////////////////////////

	/**
	 * Decorated model, evaluated only from {@link #evaluate(Vector3)}.
	 */
	private final WorldMagneticModel model;

	/**
	 * Lock held while the decorated model is evaluated and the evaluation published.
	 * <p>
	 * Evaluations happen on two threads: the recompute thread, and the caller's for a point evaluated before returning.
	 * The decorated model cannot be driven from both at once.
	 * Holding the lock also keeps the recompute thread from publishing a point after a newer one evaluated by the caller.
	 * <p>
	 * It is not this object, because {@link #stop()} holds that one while it waits for the recompute thread.
	 */
	private final Object evaluationLock = new Object();

	/**
	 * Thread that performs the evaluations, or {@code null} while this model is not started.
	 * <p>
	 * It is the whole state of the model: {@link #start()} sets it, and {@link #stop()} clears it.
	 * The thread itself runs while this field still names it, so clearing the field is what ends it.
	 */
	private volatile Thread recomputeThread;

	/**
	 * Distance a point may move before the decorated model is evaluated again [m].
	 */
	private volatile double minimumDistanceBetweenEvaluations;

	/**
	 * Square of {@link #minimumDistanceBetweenEvaluations} [m^2],
	 * so that {@link #setPosition(Vector3)} needs no square root.
	 */
	private volatile double minimumDistanceBetweenEvaluationsSquared;

	/**
	 * Distance from the last evaluated point beyond which a point is a jump, evaluated before returning [m].
	 */
	private volatile double maximumDistanceBetweenEvaluations;

	/**
	 * Square of {@link #maximumDistanceBetweenEvaluations} [m^2],
	 * so that {@link #setPosition(Vector3)} needs no square root.
	 */
	private volatile double maximumDistanceBetweenEvaluationsSquared;

	/**
	 * Last completed evaluation, or {@code null} before the first {@link #setPosition(Vector3)}.
	 * <p>
	 * Written only by the evaluation, and read by {@link #getMagneticField()}.
	 * The {@link Evaluation} it points to is never modified after being published.
	 * This single volatile reference is therefore the whole publication:
	 * a reader either sees an evaluation completely, or does not see it at all.
	 */
	private volatile Evaluation evaluation;

	/**
	 * Most recent point handed over for evaluation, or {@code null} if none has been.
	 * <p>
	 * A single slot; not a queue.
	 * A point that arrives while another is still pending simply replaces it.
	 * A point evaluated before returning replaces it too, so that the recompute thread drops whatever was pending.
	 * <p>
	 * One thread writes it, and the other reads it.
	 * Neither reads and modifies it together, so a plain volatile field carries it.
	 * <p>
	 * The slot is never emptied.
	 * A point that has not been evaluated is differentiated from one it has by the identity of the vector,
	 * which holds because {@link #setPosition(Vector3)} always stores a fresh copy.
	 */
	private volatile Vector3 requestedPosition;



	////////////////////////////////////////////////////////////////
	/// PUBLIC CONSTRUCTORS
	////////////////////////////////////////////////////////////////

	/**
	 * Constructs an {@link AsynchronousWorldMagneticModel} over a model.
	 * <p>
	 * The model is not usable until {@link #start()} is called.
	 *
	 * @param model		model to decorate. It must not be used anywhere else afterwards.
	 */
	public AsynchronousWorldMagneticModel( WorldMagneticModel model )
	{
		this.model = model;
		// The maximum first: each setter checks its distance against the other one.
		this.setMaximumDistanceBetweenEvaluations( DEFAULT_MAXIMUM_DISTANCE_BETWEEN_EVALUATIONS );
		this.setMinimumDistanceBetweenEvaluations( DEFAULT_MINIMUM_DISTANCE_BETWEEN_EVALUATIONS );
	}



	////////////////////////////////////////////////////////////////
	/// PUBLIC METHODS
	////////////////////////////////////////////////////////////////

	/**
	 * {@inheritDoc}
	 * <p>
	 * Unlike {@link WorldMagneticModel#setPosition(Vector3)}, this does not evaluate anything unless it has to.
	 * The decorated model is evaluated on the first call.
	 * Afterwards, it is evaluated only when the position has moved more than
	 * {@link #minimumDistanceBetweenEvaluations()} from the point the stored field belongs to.
	 * Even then, this method does not wait for the evaluation:
	 * {@link #getMagneticField()} keeps answering with the field already computed until it completes.
	 * <p>
	 * A jump is the exception: a position more than {@link #maximumDistanceBetweenEvaluations()} from that point.
	 * It is evaluated before returning, as the first call is, and a warning is printed.
	 * <p>
	 * The position is copied, so the caller is free to reuse the vector it passes.
	 *
	 * @param position		evaluation point in the Earth-fixed Cartesian frame. [m]
	 * @throws IllegalArgumentException	if the position is the origin. It is the one position the decorated model cannot
	 * 									be evaluated at.
	 * @throws IllegalStateException	if this model is not started.
	 */
	public void setPosition( Vector3 position )
	{
		if(  position.normSquared() == 0.0  ) {
			// The only position the decorated model rejects.
			// Checking it here throws at the thread that passed it, and leaves the evaluation unable to fail.
			throw new IllegalArgumentException( "The position must not be the origin." );
		}
		Thread thread = this.recomputeThread;
		if(  thread == null  ) {
			throw new IllegalStateException( "This model is not started; call start() before setting a position." );
		}
		Evaluation lastEvaluation = this.evaluation;
		if(  lastEvaluation == null  ) {
			// There is nothing for the getter to answer with yet, so this one call waits for its evaluation.
			this.evaluateBeforeReturning( position );
			return;
		}
		double distanceSquared = squaredDistanceBetween( lastEvaluation , position );  // [m^2]
		// A NaN distance fails both comparisons, so a position with a NaN component is never evaluated.
		if(  distanceSquared > this.maximumDistanceBetweenEvaluationsSquared  ) {
			// A jump: the stored field belongs to a distant point, so this call waits for its evaluation,
			// just as the first one does.
			this.warnOfJump( Math.sqrt( distanceSquared ) );
			this.evaluateBeforeReturning( position );
		} else if(  distanceSquared > this.minimumDistanceBetweenEvaluationsSquared  ) {
			// Far: the point is handed over, and the stored field serves until it has been evaluated.
			this.requestedPosition = position.copy();
			// Unparking a thread that is not parked leaves it a permit, which its next park() consumes.
			// A point handed over while the thread is between two evaluations is therefore still seen.
			LockSupport.unpark( thread );
		} else {
			// Near: the stored field still serves, so there is nothing to do.
		}
	}


	/**
	 * {@inheritDoc}
	 * <p>
	 * Note that since the class evaluates in a separate thread, the returned magnetic field vector corresponds to the last
	 * evaluation; not necessarily to the last set position.
	 * <p>
	 * Unlike {@link WorldMagneticModel#getMagneticField()}, the instance returned is not reused.
	 * Each evaluation publishes a new one, and one already handed out is never modified afterwards.
	 * A caller that keeps the reference therefore keeps a coherent value.
	 * It must call this again to see a newer evaluation.
	 * A single reused instance would not do here, because an evaluation overwriting it could be seen half done.
	 * The returned vector must not be modified.
	 *
	 * @return	magnetic field. [T]
	 */
	public Vector3 getMagneticField()
	{
		return this.lastEvaluation().magneticField;
	}


	/**
	 * Returns the distance two consecutive evaluations are at least apart [m].
	 *
	 * @return	minimum distance between evaluations. [m]
	 */
	public double minimumDistanceBetweenEvaluations()
	{
		return this.minimumDistanceBetweenEvaluations;
	}


	/**
	 * Sets the distance two consecutive evaluations are at least apart.
	 * <p>
	 * This is the one knob that trades evaluations for accuracy.
	 * The field error grows linearly with this distance.
	 * Measured with WMM2025, as the largest change over a global grid, in whichever direction changes it most:
	 * <pre>
	 *   distance between evaluations      max field error
	 *                       100 m                3.4 nT
	 *                       250 m                8.6 nT
	 *                      1000 m               34.4 nT
	 *                      5000 m              171.9 nT
	 * </pre>
	 * A magnetometer's calibration error is normally larger than any of these, so this can be loosened freely.
	 * <p>
	 * It takes effect on the next {@link #setPosition(Vector3)}.
	 * The stored field is left alone, so shortening it does not evaluate anything by itself.
	 *
	 * @param distance		minimum distance between evaluations. [m]
	 * @throws IllegalArgumentException	if the distance is not positive,
	 * 									or not smaller than {@link #maximumDistanceBetweenEvaluations()}.
	 */
	public void setMinimumDistanceBetweenEvaluations( double distance )
	{
		if(  !( distance > 0.0 )  ) {
			throw new IllegalArgumentException( "The minimum distance between evaluations must be positive." );
		}
		if(  !( distance < this.maximumDistanceBetweenEvaluations )  ) {
			throw new IllegalArgumentException( "The minimum distance between evaluations must be smaller than the maximum "
					+ "distance between evaluations, " + this.maximumDistanceBetweenEvaluations + " m." );
		}
		this.minimumDistanceBetweenEvaluationsSquared = distance * distance;
		this.minimumDistanceBetweenEvaluations = distance;
	}


	/**
	 * Returns the distance from the last evaluated point beyond which a point is a jump [m].
	 *
	 * @return	maximum distance between evaluations. [m]
	 */
	public double maximumDistanceBetweenEvaluations()
	{
		return this.maximumDistanceBetweenEvaluations;
	}


	/**
	 * Sets the distance from the last evaluated point beyond which a point is a jump.
	 * <p>
	 * A jump is evaluated before {@link #setPosition(Vector3)} returns, and a warning is printed.
	 * The distance must be far more than the point moves while one evaluation runs,
	 * so that continuous motion never reaches it.
	 * <p>
	 * It takes effect on the next {@link #setPosition(Vector3)}.
	 *
	 * @param distance		maximum distance between evaluations. [m]
	 * @throws IllegalArgumentException	if the distance is not larger than {@link #minimumDistanceBetweenEvaluations()}.
	 */
	public void setMaximumDistanceBetweenEvaluations( double distance )
	{
		if(  !( distance > this.minimumDistanceBetweenEvaluations )  ) {
			throw new IllegalArgumentException( "The maximum distance between evaluations must be larger than the minimum "
					+ "distance between evaluations, " + this.minimumDistanceBetweenEvaluations + " m." );
		}
		this.maximumDistanceBetweenEvaluationsSquared = distance * distance;
		this.maximumDistanceBetweenEvaluations = distance;
	}


	/**
	 * Returns the decimal year the decorated model is propagated to.
	 *
	 * @return	decimal year in use.
	 */
	public double decimalYear()
	{
		return this.model.decimalYear();
	}


	/**
	 * Propagates the decorated model's coefficients to a decimal year.
	 * <p>
	 * This rewrites the coefficients every evaluation reads, so it is only accepted while this model is stopped.
	 * Stop it, set the year, and start it again.
	 * <p>
	 * The stored field belongs to the coefficients it was computed with, so it is discarded.
	 * {@link #getMagneticField()} throws until the next {@link #setPosition(Vector3)} has evaluated.
	 *
	 * @param decimalYear	decimal year to propagate the coefficients to.
	 * @throws IllegalStateException	if this model is started.
	 */
	public synchronized void setDecimalYear( double decimalYear )
	{
		if(  this.recomputeThread != null  ) {
			throw new IllegalStateException( "This model is started; stop() it before changing the decimal year." );
		}
		this.model.setDecimalYear( decimalYear );
		this.evaluation = null;
		this.requestedPosition = null;
	}


	/**
	 * Returns the epoch of the decorated model.
	 *
	 * @return	model epoch, as a decimal year.
	 */
	public double epoch()
	{
		return this.model.epoch();
	}


	/**
	 * Returns the name of the decorated model.
	 *
	 * @return	model name.
	 */
	public String modelName()
	{
		return this.model.modelName();
	}


	/**
	 * Returns the release date of the decorated model.
	 *
	 * @return	release date.
	 */
	public String releaseDate()
	{
		return this.model.releaseDate();
	}


	/**
	 * Returns the maximum degree of the decorated model.
	 *
	 * @return	maximum degree.
	 */
	public int maximumDegree()
	{
		return this.model.maximumDegree();
	}


	/**
	 * Returns the cosine Gauss coefficient  g_n^m  of the decorated model [nT].
	 *
	 * @param n		degree in the range n = 1 , 2 , ... , {@link #maximumDegree()}.
	 * @param m		order in the range m = 0 , 1 , ... , n.
	 * @return	cosine Gauss coefficient  g_n^m . [nT]
	 */
	public double gaussG( int n , int m )
	{
		return this.model.gaussG( n , m );
	}


	/**
	 * Returns the sine Gauss coefficient  h_n^m  of the decorated model [nT].
	 *
	 * @param n		degree in the range n = 1 , 2 , ... , {@link #maximumDegree()}.
	 * @param m		order in the range m = 0 , 1 , ... , n.
	 * @return	sine Gauss coefficient  h_n^m . [nT]
	 */
	public double gaussH( int n , int m )
	{
		return this.model.gaussH( n , m );
	}


	/**
	 * Starts the thread that performs the evaluations.
	 * <p>
	 * {@link #setPosition(Vector3)} needs it, and refuses to run before this is called.
	 * <p>
	 * Creating the thread costs about as much as an evaluation.
	 * Doing it here, rather than when the first evaluation is needed, keeps that cost out of whatever loop is calling
	 * {@link #setPosition(Vector3)}.
	 * <p>
	 * The thread is a daemon, and it stays parked between evaluations.
	 * Calling this on a model that is already started has no effect.
	 */
	public synchronized void start()
	{
		if(  this.recomputeThread != null  ) {
			return;
		}
		Thread thread = new Thread( this::recomputeLoop , "AsynchronousWorldMagneticModel-recompute" );
		thread.setDaemon( true );
		// Named before it runs, because the thread runs only while this field still names it.
		this.recomputeThread = thread;
		thread.start();
	}


	/**
	 * Stops the thread that performs the evaluations, and waits for it to finish.
	 * <p>
	 * An evaluation already under way is allowed to complete, so this call may take as long as one evaluation.
	 * Once it returns, nothing else will change on its own.
	 * <p>
	 * The stored field remains readable, but {@link #setPosition(Vector3)} refuses to run.
	 * The model can be started again with {@link #start()}.
	 * Calling this on a model that is not started has no effect.
	 */
	public synchronized void stop()
	{
		Thread thread = this.recomputeThread;
		if(  thread == null  ) {
			return;
		}
		this.recomputeThread = null;
		LockSupport.unpark( thread );
		try {
			thread.join();
		} catch( InterruptedException e ) {
			Thread.currentThread().interrupt();
		}
	}



	////////////////////////////////////////////////////////////////
	/// PRIVATE METHODS
	////////////////////////////////////////////////////////////////

	/**
	 * Returns the last completed evaluation.
	 *
	 * @return	last completed evaluation.
	 * @throws IllegalStateException	if no position has been evaluated yet.
	 */
	private Evaluation lastEvaluation()
	{
		Evaluation lastEvaluation = this.evaluation;
		if(  lastEvaluation == null  ) {
			throw new IllegalStateException( "No position has been evaluated yet." );
		}
		return lastEvaluation;
	}


	/**
	 * Returns whether a position lies further than {@link #minimumDistanceBetweenEvaluations} from an evaluated point.
	 *
	 * @param lastEvaluation	evaluation whose point is compared against.
	 * @param position			position to compare. [m]
	 * @return	true if the decorated model is to be evaluated again.
	 */
	private boolean isFarFrom( Evaluation lastEvaluation , Vector3 position )
	{
		return (  squaredDistanceBetween( lastEvaluation , position ) > this.minimumDistanceBetweenEvaluationsSquared  );
	}


	/**
	 * Evaluates a position on the calling thread, and publishes the evaluation before returning.
	 * <p>
	 * The position also replaces the point pending in the slot, inside the lock, so that the recompute thread drops it.
	 * Otherwise it could evaluate that older point afterwards, and publish it over this one.
	 *
	 * @param position	position to evaluate. It is copied. [m]
	 */
	private void evaluateBeforeReturning( Vector3 position )
	{
		Vector3 point = position.copy();
		synchronized( this.evaluationLock ) {
			this.requestedPosition = point;
			this.evaluation = this.evaluate( point );
		}
	}


	/**
	 * Prints a warning that a position jumped further than {@link #maximumDistanceBetweenEvaluations}.
	 *
	 * @param distance	distance the position jumped from the last evaluated point. [m]
	 */
	private void warnOfJump( double distance )
	{
		System.out.println( "Warning: AsynchronousWorldMagneticModel: the position jumped " + distance
				+ " m from the last evaluated point, more than the maximum distance between evaluations, "
				+ this.maximumDistanceBetweenEvaluations + " m. "
				+ "It is evaluated before returning, so the field will be right, but this model is meant to follow a "
				+ "single point that moves continuously: use a separate instance for each distant location." );
	}


	/**
	 * Returns the squared distance between a position and an evaluated point [m^2].
	 *
	 * @param lastEvaluation	evaluation whose point is compared against.
	 * @param position			position to compare. [m]
	 * @return	squared distance between the position and the evaluated point. [m^2]
	 */
	private static double squaredDistanceBetween( Evaluation lastEvaluation , Vector3 position )
	{
		double dx = position.x() - lastEvaluation.position.x();
		double dy = position.y() - lastEvaluation.position.y();
		double dz = position.z() - lastEvaluation.position.z();
		return ( dx * dx + dy * dy + dz * dz );
	}


	/**
	 * Evaluates every point that is requested, parking in between, until {@link #stop()} is called.
	 * <p>
	 * Runs in {@link #recomputeThread}, and only while that field still names this thread.
	 * It loops rather than parking after a single evaluation, so a point that arrives while it is busy is picked up on
	 * the next turn.
	 */
	private void recomputeLoop()
	{
		Vector3 evaluatedRequest = null;
		while(  this.recomputeThread == Thread.currentThread()  ) {
			if(  this.requestedPosition == evaluatedRequest  ) {
				LockSupport.park();
				continue;
			}
			synchronized( this.evaluationLock ) {
				// The slot is read inside the lock, where a point evaluated before returning is placed in it too.
				// So the point read is never older than the published evaluation, and cannot be published over a newer one.
				// It is also the newest one, so a slot that keeps changing cannot make the thread pass over every point it reads.
				Vector3 request = this.requestedPosition;
				evaluatedRequest = request;
				// The point was measured against whatever was published when it was handed over.
				// What is published now may be newer, and may already cover it, so it is measured again against that.
				// The evaluation read here is never null: a point is only handed over once one has been published, and a
				// point evaluated before returning is published inside this lock.
				if(  !this.isFarFrom( this.evaluation , request )  ) {
					continue;
				}
				this.evaluation = this.evaluate( request );
			}
		}
	}


	/**
	 * Drives the decorated model to a point and takes the field it yields there.
	 * <p>
	 * The field is copied because the decorated model hands out the same instance every time, and overwrites it.
	 *
	 * @param position	point to evaluate at, already owned by this class. [m]
	 * @return	evaluation at the point.
	 */
	private Evaluation evaluate( Vector3 position )
	{
		this.model.setPosition( position );
		return new Evaluation( position , this.model.getMagneticField().copy() );
	}



	////////////////////////////////////////////////////////////////
	/// PRIVATE CLASSES
	////////////////////////////////////////////////////////////////

	/**
	 * The field the decorated model yields at one point, together with the point itself.
	 * <p>
	 * Never modified after being published.
	 * Handing it to any number of reading threads through a single volatile field is therefore safe.
	 */
	private static final class Evaluation
	{
		/**
		 * Point the field below belongs to, in the Earth-fixed Cartesian frame. [m]
		 */
		private final Vector3 position;

		/**
		 * Magnetic field at {@link #position}. [T]
		 */
		private final Vector3 magneticField;


		/**
		 * Constructs an {@link Evaluation}.
		 *
		 * @param position			point the field belongs to. [m]
		 * @param magneticField		magnetic field at the point. [T]
		 */
		private Evaluation( Vector3 position , Vector3 magneticField )
		{
			this.position = position;
			this.magneticField = magneticField;
		}
	}

}
