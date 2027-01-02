package dev.escalated.services;

import dev.escalated.config.EscalatedTransactionManagers;
import dev.escalated.models.AgentCapacity;
import dev.escalated.models.AgentProfile;
import dev.escalated.models.AgentSkill;
import dev.escalated.models.Skill;
import dev.escalated.repositories.AgentCapacityRepository;
import dev.escalated.repositories.AgentProfileRepository;
import dev.escalated.repositories.AgentSkillRepository;
import dev.escalated.repositories.SkillRepository;
import dev.escalated.repositories.TicketRepository;

import jakarta.persistence.EntityNotFoundException;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.Set;

@Service
public class AgentService {
    @org.springframework.beans.factory.annotation.Autowired
    private dev.escalated.security.TicketAccess access;

    private final AgentProfileRepository agentRepository;
    private final AgentCapacityRepository capacityRepository;
    private final SkillRepository skillRepository;
    private final AgentSkillRepository agentSkillRepository;
    private final TicketRepository ticketRepository;

    public AgentService(AgentProfileRepository agentRepository,
                        AgentCapacityRepository capacityRepository,
                        SkillRepository skillRepository,
                        AgentSkillRepository agentSkillRepository,
                        TicketRepository ticketRepository) {
        this.agentRepository = agentRepository;
        this.capacityRepository = capacityRepository;
        this.skillRepository = skillRepository;
        this.agentSkillRepository = agentSkillRepository;
        this.ticketRepository = ticketRepository;
    }

    @Transactional(transactionManager = EscalatedTransactionManagers.ESCALATED, readOnly = true)
    public AgentProfile findById(Long id) {
        return agentRepository.findById(id)
                .orElseThrow(() -> new EntityNotFoundException("Agent not found: " + id));
    }

    @Transactional(transactionManager = EscalatedTransactionManagers.ESCALATED, readOnly = true)
    public AgentProfile findByEmail(String email) {
        return agentRepository.findByEmail(email)
                .orElseThrow(() -> new EntityNotFoundException("Agent not found: " + email));
    }

    @Transactional(transactionManager = EscalatedTransactionManagers.ESCALATED, readOnly = true)
    public List<AgentProfile> findAll() {
        return agentRepository.findByActiveTrueOrderByName();
    }

    @Transactional(transactionManager = EscalatedTransactionManagers.ESCALATED, readOnly = true)
    public List<AgentProfile> findByDepartment(Long departmentId) {
        return agentRepository.findByDepartmentIdAndActiveTrueOrderByName(departmentId);
    }

    @Transactional(transactionManager = EscalatedTransactionManagers.ESCALATED)
    public AgentProfile create(String name, String email, Long departmentId, Long roleId) {
        AgentProfile agent = new AgentProfile();
        agent.setName(name);
        agent.setEmail(email);

        if (departmentId != null) {
            agent.setDepartment(new dev.escalated.models.Department());
            agent.getDepartment().setId(departmentId);
        }
        if (roleId != null) {
            agent.setRole(new dev.escalated.models.Role());
            agent.getRole().setId(roleId);
        }

        AgentProfile saved = agentRepository.save(agent);

        AgentCapacity capacity = new AgentCapacity();
        capacity.setAgent(saved);
        capacity.setMaxTickets(20);
        capacityRepository.save(capacity);

        return saved;
    }

    @Transactional(transactionManager = EscalatedTransactionManagers.ESCALATED)
    public AgentProfile update(Long id, String name, String phone, String signature, boolean available) {
        AgentProfile agent = findById(id);
        if (name != null) {
            agent.setName(name);
        }
        agent.setPhone(phone);
        agent.setSignature(signature);
        agent.setAvailable(available);
        return agentRepository.save(agent);
    }

    @Transactional(transactionManager = EscalatedTransactionManagers.ESCALATED)
    public void updateCapacity(Long agentId, int maxTickets, int weight) {
        AgentCapacity capacity = capacityRepository.findByAgentId(agentId)
                .orElseGet(() -> {
                    AgentCapacity nc = new AgentCapacity();
                    nc.setAgent(findById(agentId));
                    return nc;
                });
        capacity.setMaxTickets(maxTickets);
        capacity.setWeight(weight);
        capacity.setCurrentTickets(ticketRepository.countActiveTicketsByAgent(agentId));
        capacityRepository.save(capacity);
    }

    @Transactional(transactionManager = EscalatedTransactionManagers.ESCALATED)
    public void addSkill(Long agentId, Long skillId) {
        if (agentSkillRepository.existsByUserIdAndSkill_Id(agentId, skillId)) {
            return;
        }
        findById(agentId);
        Skill skill = skillRepository.findById(skillId)
                .orElseThrow(() -> new EntityNotFoundException("Skill not found: " + skillId));
        AgentSkill row = new AgentSkill();
        row.setUserId(agentId);
        row.setSkill(skill);
        row.setProficiency(3);
        agentSkillRepository.save(row);
    }

    @Transactional(transactionManager = EscalatedTransactionManagers.ESCALATED)
    public void removeSkill(Long agentId, Long skillId) {
        agentSkillRepository.deleteByUserIdAndSkill_Id(agentId, skillId);
    }

    @Transactional(transactionManager = EscalatedTransactionManagers.ESCALATED, readOnly = true)
    public Optional<AgentProfile> findBestAvailableAgent(Long departmentId, Set<Long> requiredSkillIds) {
        if (access != null && access.enabled()) {
            return Optional.empty();
        }
        return findBestAvailableAgent(null, departmentId, requiredSkillIds);
    }

    @Transactional(transactionManager = EscalatedTransactionManagers.ESCALATED, readOnly = true)
    public Optional<AgentProfile> findBestAvailableAgentForTicket(
            dev.escalated.models.Ticket ticket, Set<Long> requiredSkillIds) {
        return findBestAvailableAgent(
                ticket,
                ticket.getDepartment() == null ? null : ticket.getDepartment().getId(),
                requiredSkillIds);
    }

    private Optional<AgentProfile> findBestAvailableAgent(
            dev.escalated.models.Ticket ticket, Long departmentId, Set<Long> requiredSkillIds) {
        List<AgentProfile> candidates;

        if (requiredSkillIds != null && !requiredSkillIds.isEmpty()) {
            Long firstSkillId = requiredSkillIds.iterator().next();
            candidates = agentRepository.findAvailableAgentsWithSkill(firstSkillId);

            if (requiredSkillIds.size() > 1) {
                candidates = candidates.stream()
                        .filter(agent -> requiredSkillIds.stream()
                                .allMatch(sid -> agentSkillRepository.existsByUserIdAndSkill_Id(
                                        agent.getId(), sid)))
                        .toList();
            }
        } else if (departmentId != null && (access == null || !access.enabled())) {
            candidates = agentRepository.findByDepartmentIdAndActiveTrueOrderByName(departmentId).stream()
                    .filter(AgentProfile::isAvailable)
                    .toList();
        } else {
            candidates = agentRepository.findByAvailableTrueAndActiveTrueOrderByName();
        }

        return candidates.stream()
                .filter(ExtensionService::staff)
                .filter(
                        agent ->
                                access == null
                                        || (ticket == null
                                                ? !access.enabled()
                                                : access.canChoose(ticket, agent)))
                .filter(
                        agent -> {
                            AgentCapacity cap = agent.getCapacity();
                            return cap == null || cap.hasCapacity();
                        })
                .min(
                        Comparator.comparingDouble(
                                agent -> {
                                    AgentCapacity cap = agent.getCapacity();
                                    return cap != null ? cap.getUtilization() : 0.0;
                                }));
    }

    @Transactional(transactionManager = EscalatedTransactionManagers.ESCALATED)
    public void refreshCapacityCount(Long agentId) {
        capacityRepository.findByAgentId(agentId).ifPresent(capacity -> {
            int count = ticketRepository.countActiveTicketsByAgent(agentId);
            capacity.setCurrentTickets(count);
            capacityRepository.save(capacity);
        });
    }
}
