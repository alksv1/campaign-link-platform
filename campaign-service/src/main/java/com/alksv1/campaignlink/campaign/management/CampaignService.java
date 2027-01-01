package com.alksv1.campaignlink.campaign.management;

import com.alksv1.campaignlink.campaign.outbox.PolicyOutbox;
import com.alksv1.campaignlink.campaign.web.ApiException;
import com.alksv1.campaignlink.common.api.ErrorCode;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;

@Service
public class CampaignService {
    private final CampaignMapper mapper;
    private final PolicyOutbox outbox;

    public CampaignService(CampaignMapper mapper, PolicyOutbox outbox) {
        this.mapper = mapper;
        this.outbox = outbox;
    }

    public Campaign find(long id) {
        return required(mapper.find(id));
    }

    public Campaign lock(long id) {
        return required(mapper.lock(id));
    }

    private Campaign required(Campaign campaign) {
        if (campaign == null) {
            throw new ApiException(ErrorCode.CAMPAIGN_NOT_FOUND);
        }
        return campaign;
    }

    public List<Campaign> list() {
        return mapper.list();
    }

    @Transactional
    public Campaign create(Campaign.Input input) {
        var row = new CampaignMapper.NewCampaign(input);
        mapper.insert(row);
        return find(row.id);
    }

    @Transactional
    public Campaign update(long id, Campaign.Input input) {
        Campaign previous = lock(id);
        if (previous.status() == Campaign.Status.BLOCKED) {
            throw new ApiException(ErrorCode.CAMPAIGN_CONFLICT);
        }
        mapper.update(id, input);
        return syncIfChanged(previous);
    }

    @Transactional
    public Campaign setBlocked(long id, boolean blocked) {
        Campaign previous = lock(id);
        if (blocked == (previous.status() == Campaign.Status.BLOCKED)) {
            return previous;
        }
        mapper.status(id, blocked ? Campaign.Status.BLOCKED : Campaign.Status.ACTIVE);
        return syncIfChanged(previous);
    }

    private Campaign syncIfChanged(Campaign previous) {
        Campaign current = find(previous.id());
        boolean windowChanged = current.windowChanged(previous);
        if (current.policy() != previous.policy() || windowChanged) {
            return sync(current, windowChanged);
        }
        return current;
    }

    // The caller holds the campaign row lock until both writes commit.
    @Transactional(propagation = Propagation.MANDATORY)
    public Campaign sync(Campaign current, boolean updateWindow) {
        mapper.incrementVersion(current.id());
        Campaign versioned = find(current.id());
        outbox.enqueue(versioned, updateWindow);
        return versioned;
    }
}
