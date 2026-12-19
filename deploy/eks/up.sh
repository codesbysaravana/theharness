#!/usr/bin/env bash
# Builds the cluster this repo's Kubernetes path is tested on, one stage at a time, so each stage can
# be run, checked and re-run without repeating what is already there:
#
#   deploy/eks/up.sh cluster     the control plane (returns as soon as AWS accepts it; ~12 min to ACTIVE)
#   deploy/eks/up.sh nodes       a managed node group of two t3.large, one per AZ where possible
#   deploy/eks/up.sh addons      vpc-cni, coredns, kube-proxy, efs-csi-driver
#   deploy/eks/up.sh efs         an encrypted EFS filesystem, a mount target per node subnet, and the
#                                efs-rwx StorageClass that provisions ReadWriteMany claims on it
#   deploy/eks/up.sh kubeconfig  point kubectl at the cluster
#   deploy/eks/up.sh status      what exists right now
#
# Everything is named theharness-*, and down.sh removes all of it. Nothing here needs eksctl.
set -euo pipefail
CLUSTER=${CLUSTER:-theharness}
REGION=${REGION:-ap-south-1}
NODE_TYPE=${NODE_TYPE:-t3.large}
NODE_COUNT=${NODE_COUNT:-2}
K8S_VERSION=${K8S_VERSION:-}
STAGE=${1:-status}

say() { echo "== $*"; }

cluster_state() {
  aws eks describe-cluster --region "$REGION" --name "$CLUSTER" \
    --query 'cluster.status' --output text 2>/dev/null || echo "MISSING"
}

vpc_id() {
  aws eks describe-cluster --region "$REGION" --name "$CLUSTER" \
    --query 'cluster.resourcesVpcConfig.vpcId' --output text
}

node_subnets() {
  aws eks describe-cluster --region "$REGION" --name "$CLUSTER" \
    --query 'cluster.resourcesVpcConfig.subnetIds[]' --output text
}

ensure_role() {
  local name=$1 service=$2 policy=$3
  local trust="{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\",\"Principal\":{\"Service\":\"$service\"},\"Action\":\"sts:AssumeRole\"}]}"
  if ! aws iam get-role --role-name "$name" >/dev/null 2>&1; then
    aws iam create-role --role-name "$name" --assume-role-policy-document "$trust" >/dev/null
  else
    # The principal is what goes wrong when a role is made by hand: EKS refuses a node group whose
    # cluster role does not trust eks.amazonaws.com, and only says so at that point.
    aws iam update-assume-role-policy --role-name "$name" --policy-document "$trust"
  fi
  aws iam attach-role-policy --role-name "$name" --policy-arn "$policy"
}

case "$STAGE" in
  cluster)
    if [ "$(cluster_state)" = "MISSING" ]; then
      say "roles"
      ensure_role theharness-eks-cluster eks.amazonaws.com arn:aws:iam::aws:policy/AmazonEKSClusterPolicy
      ensure_role theharness-eks-node ec2.amazonaws.com arn:aws:iam::aws:policy/AmazonEKSWorkerNodePolicy
      ensure_role theharness-eks-node ec2.amazonaws.com arn:aws:iam::aws:policy/AmazonEKS_CNI_Policy
      ensure_role theharness-eks-node ec2.amazonaws.com arn:aws:iam::aws:policy/AmazonEC2ContainerRegistryReadOnly
      CLUSTER_ROLE=$(aws iam get-role --role-name theharness-eks-cluster --query 'Role.Arn' --output text)

      say "default VPC subnets"
      SUBNETS=$(aws ec2 describe-subnets --region "$REGION" \
        --filters Name=default-for-az,Values=true \
        --query 'Subnets[].SubnetId' --output text)
      SUBNET_CSV=$(echo "$SUBNETS" | tr '\t' ',' | sed 's/,$//')

      say "create cluster $CLUSTER in $REGION"
      if [ -n "$K8S_VERSION" ]; then
        aws eks create-cluster --region "$REGION" --name "$CLUSTER" --role-arn "$CLUSTER_ROLE" \
          --resources-vpc-config "subnetIds=$SUBNET_CSV,endpointPublicAccess=true,endpointPrivateAccess=true" \
          --kubernetes-version "$K8S_VERSION" \
          --tags app=theharness --query 'cluster.status' --output text
      else
        aws eks create-cluster --region "$REGION" --name "$CLUSTER" --role-arn "$CLUSTER_ROLE" \
          --resources-vpc-config "subnetIds=$SUBNET_CSV,endpointPublicAccess=true,endpointPrivateAccess=true" \
          --tags app=theharness --query 'cluster.status' --output text
      fi
    else
      say "cluster exists: $(cluster_state)"
    fi
    ;;

  nodes)
    if ! aws eks list-nodegroups --region "$REGION" --cluster-name "$CLUSTER" \
          --query 'nodegroups[0]' --output text 2>/dev/null | grep -qv '^None$'; then
      NODE_ROLE=$(aws iam get-role --role-name theharness-eks-node --query 'Role.Arn' --output text)
      SUBNETS=$(node_subnets | tr '\t' ',')
      say "node group: $NODE_COUNT x $NODE_TYPE"
      aws eks create-nodegroup --region "$REGION" --cluster-name "$CLUSTER" \
        --nodegroup-name main --node-role "$NODE_ROLE" \
        --subnets ${SUBNETS//,/ } \
        --instance-types "$NODE_TYPE" --capacity-type ON_DEMAND \
        --scaling-config "minSize=$NODE_COUNT,maxSize=$((NODE_COUNT + 1)),desiredSize=$NODE_COUNT" \
        --ami-type AL2023_x86_64_STANDARD \
        --disk-size 50 \
        --labels app=theharness \
        --tags app=theharness \
        --query 'nodegroup.status' --output text
    else
      say "node group exists: $(aws eks list-nodegroups --region "$REGION" --cluster-name "$CLUSTER" --query 'nodegroups[0]' --output text)"
    fi
    ;;

  addons)
    # The EFS CSI driver is what makes a ReadWriteMany claim possible: without it a claim backed by
    # EFS has no controller to mount it on a node.
    NODE_ROLE_NAME=theharness-eks-node
    aws iam attach-role-policy --role-name "$NODE_ROLE_NAME" \
      --policy-arn arn:aws:iam::aws:policy/service-role/AmazonEFSCSIDriverPolicy
    # The EBS driver is only for the Postgres and Redis pods the test runs in-cluster; a deployment
    # that uses a managed database does not need it.
    aws iam attach-role-policy --role-name "$NODE_ROLE_NAME" \
      --policy-arn arn:aws:iam::aws:policy/service-role/AmazonEBSCSIDriverPolicy
    # The VPC CNI only enforces NetworkPolicy when its policy agent is on. Without this the chart's
    # default-deny for sandbox pods is a document, not a rule: a sandbox reaches the internet and the
    # instance metadata endpoint, which is exactly what a sandbox must not do.
    for addon in vpc-cni coredns kube-proxy aws-efs-csi-driver aws-ebs-csi-driver eks-pod-identity-agent; do
      if aws eks describe-addon --region "$REGION" --cluster-name "$CLUSTER" --addon-name "$addon" >/dev/null 2>&1; then
        say "$addon exists"
      else
        say "addon $addon"
        if [ "$addon" = "vpc-cni" ]; then
          aws eks create-addon --region "$REGION" --cluster-name "$CLUSTER" --addon-name "$addon" \
            --configuration-values '{"enableNetworkPolicy":"true"}' \
            --query 'addon.status' --output text 2>/dev/null \
            || echo "  (the cluster may need to be ACTIVE first)"
        else
          aws eks create-addon --region "$REGION" --cluster-name "$CLUSTER" --addon-name "$addon" \
            --query 'addon.status' --output text 2>/dev/null \
            || echo "  (the cluster may need to be ACTIVE first)"
        fi
      fi
    done

    # Both storage drivers need their own credentials. Attaching the policies to the node role does
    # nothing for the controller pods, which cannot reach IMDS, and the symptom is a claim stuck in
    # Pending with "no EC2 IMDS role found".
    for pair in "efs-csi-controller-sa theharness-efs-csi AmazonEFSCSIDriverPolicy" \
                "ebs-csi-controller-sa theharness-ebs-csi AmazonEBSCSIDriverPolicy"; do
      set -- $pair
      sa=$1; role=$2; policy=$3
      if ! aws iam get-role --role-name "$role" >/dev/null 2>&1; then
        aws iam create-role --role-name "$role" --assume-role-policy-document '{
          "Version":"2012-10-17",
          "Statement":[{"Effect":"Allow","Principal":{"Service":"pods.eks.amazonaws.com"},
                        "Action":["sts:AssumeRole","sts:TagSession"]}]}' >/dev/null
      fi
      aws iam attach-role-policy --role-name "$role" \
        --policy-arn "arn:aws:iam::aws:policy/service-role/$policy" >/dev/null
      if ! aws eks list-pod-identity-associations --region "$REGION" --cluster-name "$CLUSTER" \
             --namespace kube-system --query "associations[?serviceAccount=='$sa'].associationId | [0]" \
             --output text 2>/dev/null | grep -qv '^None$'; then
        aws eks create-pod-identity-association --region "$REGION" --cluster-name "$CLUSTER" \
          --namespace kube-system --service-account "$sa" \
          --role-arn "$(aws iam get-role --role-name "$role" --query 'Role.Arn' --output text)" \
          --query 'association.associationId' --output text
      fi
      say "pod identity: $sa -> $role"
    done
    kubectl -n kube-system rollout restart deploy/efs-csi-controller deploy/ebs-csi-controller 2>/dev/null || true
    ;;

  efs)
    VPC=$(vpc_id)
    CLUSTER_SG=$(aws eks describe-cluster --region "$REGION" --name "$CLUSTER" \
      --query 'cluster.resourcesVpcConfig.clusterSecurityGroupId' --output text)
    EFS_SG=$(aws ec2 describe-security-groups --region "$REGION" \
      --filters "Name=group-name,Values=theharness-efs" "Name=vpc-id,Values=$VPC" \
      --query 'SecurityGroups[0].GroupId' --output text 2>/dev/null)
    if [ -z "$EFS_SG" ] || [ "$EFS_SG" = "None" ]; then
      say "security group for NFS"
      EFS_SG=$(aws ec2 create-security-group --region "$REGION" --group-name theharness-efs \
        --description "NFS for the theharness workspace claim" --vpc-id "$VPC" \
        --query 'GroupId' --output text)
      aws ec2 authorize-security-group-ingress --region "$REGION" --group-id "$EFS_SG" \
        --protocol tcp --port 2049 --source-group "$CLUSTER_SG" >/dev/null
    fi

    FS=$(aws efs describe-file-systems --region "$REGION" \
      --query "FileSystems[?Tags[?Key=='Name'&&Value=='theharness']].FileSystemId | [0]" --output text 2>/dev/null)
    if [ -z "$FS" ] || [ "$FS" = "None" ]; then
      say "filesystem"
      FS=$(aws efs create-file-system --region "$REGION" --encrypted \
        --performance-mode generalPurpose --throughput-mode bursting \
        --tags Key=Name,Value=theharness \
        --query 'FileSystemId' --output text)
    fi
    say "filesystem $FS"

    for subnet in $(node_subnets); do
      if aws efs describe-mount-targets --region "$REGION" --file-system-id "$FS" \
           --query "MountTargets[?SubnetId=='$subnet'].MountTargetId | [0]" --output text 2>/dev/null | grep -qv '^None$'; then
        echo "  mount target in $subnet exists"
      else
        aws efs create-mount-target --region "$REGION" --file-system-id "$FS" \
          --subnet-id "$subnet" --security-groups "$EFS_SG" --query 'MountTargetId' --output text
      fi
    done

    cat <<EOF | kubectl apply -f -
apiVersion: storage.k8s.io/v1
kind: StorageClass
metadata:
  name: efs-rwx
provisioner: efs.csi.aws.com
parameters:
  provisioningMode: efs-ap
  fileSystemId: $FS
  directoryPerms: "0777"
  uid: "0"
  gid: "0"
  basePath: /theharness
reclaimPolicy: Delete
volumeBindingMode: Immediate
EOF
    echo "  storage class efs-rwx on $FS"
    ;;

  kubeconfig)
    aws eks update-kubeconfig --region "$REGION" --name "$CLUSTER" --alias "$CLUSTER"
    kubectl get nodes -o wide
    ;;

  status)
    echo "cluster: $(cluster_state)"
    aws eks list-nodegroups --region "$REGION" --cluster-name "$CLUSTER" --output text 2>/dev/null || true
    aws efs describe-file-systems --region "$REGION" \
      --query "FileSystems[?Tags[?Key=='Name'&&Value=='theharness']].[FileSystemId,LifeCycleState]" --output text 2>/dev/null || true
    ;;

  *)
    echo "usage: $0 {cluster|nodes|addons|efs|kubeconfig|status}" >&2
    exit 2
    ;;
esac
