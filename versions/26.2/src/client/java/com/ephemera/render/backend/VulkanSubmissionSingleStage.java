package com.ephemera.render.backend;

/**
 * Duck bridge mixed into {@code VulkanQueue$Submission} to allow appending the swapchain
 * {@code acquireSemaphore} wait directly onto stage 0 so the entire frame (including the
 * swapchain blit) records into one {@code VkCommandBuffer} and submits in one {@code VkSubmitInfo2}.
 */
public interface VulkanSubmissionSingleStage {
	boolean ephemera$tryPrependWaitSemaphore(long semaphore, long value, long stageMask);

	/** Marks an unsubmitted builder abandoned so subsequent {@code destroy()} calls never submit it. */
	void ephemera$abandonSubmission();
}
